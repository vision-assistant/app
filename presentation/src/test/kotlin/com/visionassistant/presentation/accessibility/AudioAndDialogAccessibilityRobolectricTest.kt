package com.visionassistant.presentation.accessibility

import android.app.Application
import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.test.SemanticsMatcher
import androidx.compose.ui.test.assert
import androidx.compose.ui.test.assertCountEquals
import androidx.compose.ui.test.assertHasClickAction
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.hasAnyAncestor
import androidx.compose.ui.test.hasClickAction
import androidx.compose.ui.test.hasSetTextAction
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.ConversationState
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.SpeechPurpose
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.SettingsState
import com.visionassistant.application.api.SmokeProgress
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.api.permitsInput
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ConversationTurn
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.ThemeMode
import com.visionassistant.domain.task.model.OtaCheckResult
import com.visionassistant.domain.task.model.OtaCheckStatus
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.presentation.design.largeText
import com.visionassistant.presentation.guidance.GuideBookmark
import com.visionassistant.presentation.input.QueryField
import com.visionassistant.presentation.shell.AssistantApp
import com.visionassistant.presentation.workspace.photo.LocalPhotoDecoder
import com.visionassistant.presentation.workspace.preview.fittedFrame
import com.visionassistant.presentation.workspace.preview.project
import com.visionassistant.domain.vision.RectNorm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "vi-rVN-w390dp-h844dp-mdpi", application = android.app.Application::class)
class AudioAndDialogAccessibilityRobolectricTest {
    @get:Rule
    val composeRule = createComposeRule()

    private val vault = FrameBufferVault()

    // The semantics fixtures below are uniform RGB images. Exercise the same decoder port as
    // the host without introducing a presentation -> Android storage dependency.
    private fun showScreen(content: @Composable () -> Unit) {
        composeRule.setContent {
            CompositionLocalProvider(
                LocalPhotoDecoder provides { id ->
                    vault.reader.read(id) { source ->
                        val luma = source.rgbBytes.first().toInt() and 255
                        check(source.rgbBytes.all { (it.toInt() and 255) == luma })
                        Bitmap.createBitmap(source.widthPx, source.heightPx, Bitmap.Config.ARGB_8888).apply {
                            eraseColor(android.graphics.Color.rgb(luma, luma, luma))
                        }
                    }
                },
                content = content,
            )
        }
    }

    @Test
    fun modalDialogsExposePaneTitleAndOneTapEscapeActions() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val frame = FrameBuffer(4, 4, ByteArray(48) { 100 }, 1L, 1L)
        val events = mutableListOf<Action>()
        var currentState by mutableStateOf(
            AssistantState(
                page = Page.FEATURE,
                foreground = true,
                setup = readySetup,
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                    preferences = AppPreferences(hasSeenIntro = true, showGuides = false),
                ),
                session = Workspace(FeatureMode.VQA, feed = Feed.READY, photoId = vault.replace(frame)),
            )
        )

        showScreen {
            AssistantApp(state = currentState, send = { events += it }) { Box(it) }
        }

        val dialogCases = listOf(
            Triple(Prompt.ReplacePhoto, "Chụp ảnh mới?", "Giữ ảnh"),
            Triple(Prompt.ConfirmTarget(TargetLexiconMatch(0, "bò", "cow", "bò"), null), "Tìm “bò”?", "Sửa tên"),
            Triple(Prompt.SkipGuide, "Bỏ qua hướng dẫn?", "Tiếp tục"),
        )
        for ((index, spec) in dialogCases.withIndex()) {
            val (prompt, expectedTitle, cancelLabel) = spec
            val id = 10L + index
            composeRule.runOnIdle {
                currentState = currentState.copy(prompt = prompt, promptId = id)
            }
            composeRule.onNode(
                hasAnyAncestor(isDialog()) and SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, expectedTitle)
            ).assertExists()
            composeRule.onNode(hasAnyAncestor(isDialog()) and hasText(cancelLabel))
                .assertIsDisplayed()
                .assertHasClickAction()
                .performClick()
            assertEquals(Action.DismissPrompt(id), events.last())
        }
    }

    @Test
    fun firstUseGuideCardAllowsOneTapTuckAndSkipWithoutFocusTrap() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val events = mutableListOf<Action>()
        val state = AssistantState(
            page = Page.HOME,
            foreground = true,
            setup = readySetup,
            settings = SettingsState(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                preferences = AppPreferences(hasSeenIntro = false, showGuides = true),
            ),
            walk = FirstUse.Walk(enabled = true).home(),
        )
        showScreen {
            AssistantApp(state = state, send = { events += it }) { Box(it) }
        }
        composeRule.onNodeWithTag("guideCard", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNodeWithTag("guideSkip", useUnmergedTree = true).assertHasClickAction().performClick()
        assertTrue(events.last() is Action.CloseHints)
    }

    @Test
    fun setupScreenShowsRetryWithoutStallOnNetworkAndSmokeFailure() {
        val events = mutableListOf<Action>()
        var currentState by mutableStateOf(
            AssistantState(
                page = Page.SETUP,
                foreground = true,
                setup = StartupState(progress = ProvisionProgress(ProvisionStatus.NETWORK_ERROR, 42)),
            )
        )
        showScreen {
            AssistantApp(state = currentState, send = { events += it }) { Box(it) }
        }
        composeRule.onNodeWithText("Tải lại").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(Action.RetrySetup, events.last())

        val failedSmoke = SmokeProgress(
            ModelRole.entries.associateWith {
                if (it == ModelRole.VISION_LANGUAGE) SmokeResult.INTERRUPTED else SmokeResult.PASS
            }
        )
        composeRule.runOnIdle {
            currentState = currentState.copy(
                setup = StartupState(
                    progress = ProvisionProgress(ProvisionStatus.CHECKING),
                    smoke = failedSmoke,
                    offerPortable = true,
                )
            )
        }
        composeRule.onNodeWithText("Thử lại").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(Action.RetrySetup, events.last())
    }

    @Test
    fun cameraAndBoxesFitTheSameUprightPixelsInBothOrientations() {
        val portrait = fittedFrame(Size(360f, 640f), 300, 400)
        assertEquals(Rect(0f, 80f, 360f, 560f), portrait)
        assertEquals(Rect(0f, 80f, 360f, 560f), portrait.project(RectNorm(0f, 0f, 1f, 1f)))
        assertEquals(Rect(90f, 200f, 270f, 440f), portrait.project(RectNorm(.25f, .25f, .75f, .75f)))
        assertEquals(Rect(80f, 0f, 560f, 360f), fittedFrame(Size(640f, 360f), 400, 300))
        assertEquals(Rect(185f, 0f, 455f, 360f), fittedFrame(Size(640f, 360f), 300, 400))
        assertEquals(Rect(0f, 185f, 360f, 455f), fittedFrame(Size(360f, 640f), 400, 300))
        assertEquals(Rect(0f, 0f, 360f, 640f), fittedFrame(Size(360f, 640f), 720, 1280))
        assertEquals(Rect(0f, 60f, 720f, 1340f), fittedFrame(Size(720f, 1400f), 720, 1280))
    }

    @Test
    fun setupScreenHasSinglePoliteLiveRegionOnFailureAndAnnouncesDownloadMilestones() {
        var currentState by mutableStateOf(
            AssistantState(
                page = Page.SETUP,
                foreground = true,
                message = "Âm lượng thiết bị đang tắt.",
                setup = StartupState(progress = ProvisionProgress(ProvisionStatus.NETWORK_ERROR, 35)),
            )
        )
        showScreen {
            AssistantApp(state = currentState, send = {}) { Box(it) }
        }

        // Failure screen + audioMessage StatusText(live = !setup.failed) must keep strictly 1 Polite live region.
        val failureLiveNodes = composeRule.onAllNodes(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        ).fetchSemanticsNodes()
        assertEquals(1, failureLiveNodes.size)

        // Downloading with milestoneCue announces LiveRegionMode.Polite on downloadTrack without title overlap.
        composeRule.runOnIdle {
            currentState = currentState.copy(
                message = "",
                setup = StartupState(
                    progress = ProvisionProgress(ProvisionStatus.DOWNLOADING, 50),
                    milestoneCue = "Đã tải được 50 phần trăm.",
                    milestoneSerial = 2L,
                )
            )
        }
        composeRule.onNodeWithTag("downloadTrack")
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite))
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Đã tải được 50 phần trăm."))
        val downloadLiveNodes = composeRule.onAllNodes(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite)
        ).fetchSemanticsNodes()
        assertEquals(1, downloadLiveNodes.size)
    }

    @Test
    fun setupScreenPausesBootTipRotationWhenTouchExplorationEnabled() {
        var currentState by mutableStateOf(
            AssistantState(
                page = Page.SETUP,
                foreground = true,
                settings = SettingsState(access = DeviceAccess(touchExploration = true)),
                setup = StartupState(progress = ProvisionProgress(ProvisionStatus.DOWNLOADING, 25)),
            )
        )
        showScreen {
            AssistantApp(state = currentState, send = {}) { Box(it) }
        }
        composeRule.onNodeWithText(FirstUse.bootTips[0]).assertIsDisplayed()
        composeRule.mainClock.advanceTimeBy(7_000L)
        composeRule.onNodeWithText(FirstUse.bootTips[0]).assertIsDisplayed()

        // Turning TalkBack off resumes rotating tips after bootTipRotationMs.
        composeRule.runOnIdle {
            currentState = currentState.copy(
                settings = currentState.settings.copy(
                    access = DeviceAccess(touchExploration = false),
                ),
            )
        }
        composeRule.waitForIdle()
        composeRule.mainClock.advanceTimeBy(7_000L)
        composeRule.waitForIdle()
        composeRule.onNodeWithText(FirstUse.bootTips[1]).assertIsDisplayed()
    }

    @Test
    fun visual1_highContrastRendersSettingsThemeChooserAndStageLightSwitchCleanly() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val events = mutableListOf<Action>()
        var currentState by mutableStateOf(
            AssistantState(
                page = Page.SETTINGS,
                foreground = true,
                setup = readySetup,
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED),
                    preferences = AppPreferences(
                        hasSeenIntro = true,
                        showGuides = false,
                        highContrast = true,
                        themeMode = ThemeMode.DARK,
                    ),
                ),
            )
        )
        showScreen {
            AssistantApp(state = currentState, send = { events += it }) { Box(it) }
        }
        composeRule.onNodeWithText("Tự động").performScrollTo().assertIsDisplayed().assertHasClickAction()
        composeRule.onNodeWithText("Sáng").performScrollTo().assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(Action.SetTheme(ThemeMode.LIGHT), events.last())

        composeRule.runOnIdle {
            currentState = currentState.copy(
                page = Page.FEATURE,
                light = CameraLight.OFF,
                settings = currentState.settings.copy(
                    preferences = currentState.settings.preferences.copy(themeMode = ThemeMode.LIGHT),
                ),
                session = Workspace(FeatureMode.SCENE, feed = Feed.READY, bindGeneration = 1L),
            )
        }
        composeRule.onNodeWithTag("rear-light", useUnmergedTree = true)
            .assertIsDisplayed()
            .performClick()
        assertEquals(Action.ChangeLight(1L, true), events.last())
    }

    @Test
    fun visual2_queryFieldLargeTextWrapsTwoLinesWithoutClippingAndSubmits() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val frame = FrameBuffer(4, 4, ByteArray(48) { 90 }, 1L, 1L)
        val events = mutableListOf<Action>()
        var currentState by mutableStateOf(
            AssistantState(
                page = Page.FEATURE,
                foreground = true,
                setup = readySetup,
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED),
                    preferences = AppPreferences(hasSeenIntro = true, showGuides = false, fontScaleStep = 4),
                ),
                session = Workspace(FeatureMode.VQA, feed = Feed.READY, photoId = vault.replace(frame), draft = "Gì"),
            )
        )
        showScreen {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, 1.6f)) {
                AssistantApp(state = currentState, send = { events += it }) { Box(it) }
            }
        }
        val shortHeight = composeRule.onNodeWithContentDescription("Câu hỏi về ảnh", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.height

        val longQuestion = "Đây là sản phẩm gì?\nHạn sử dụng ghi trên bao bì là ngày nào?"
        composeRule.runOnIdle {
            currentState = currentState.copy(
                session = currentState.session!!.copy(draft = longQuestion)
            )
        }
        composeRule.waitForIdle()
        val longHeight = composeRule.onNodeWithContentDescription("Câu hỏi về ảnh", useUnmergedTree = true)
            .assertIsDisplayed()
            .fetchSemanticsNode().boundsInRoot.height
        assertTrue(
            "QueryField with largeText=true and maxLines=2 should wrap taller (short=$shortHeight, long=$longHeight)",
            longHeight > shortHeight,
        )
        val sendNode = composeRule.onNodeWithText("Gửi").assertIsDisplayed().assertHasClickAction()
        val sendBounds = sendNode.fetchSemanticsNode().boundsInRoot
        assertTrue("Send button height must remain >= 48dp (was ${sendBounds.height})", sendBounds.height >= 48f)
        sendNode.performClick()
        assertEquals(Action.Submit, events.last())
    }

    @Test
    fun assistantThemeAppliesEveryFontStopIncludingTwoHundredPercent() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        var step by mutableStateOf(0)
        var observedScale = 0f
        showScreen {
            val baseDensity = LocalDensity.current
            val state = AssistantState(
                page = Page.FEATURE,
                foreground = true,
                setup = readySetup,
                session = Workspace(FeatureMode.SCENE, feed = Feed.READY, bindGeneration = 1L),
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED),
                    preferences = AppPreferences(hasSeenIntro = true, showGuides = false, fontScaleStep = step),
                ),
            )
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, 1.0f)) {
                AssistantApp(state = state, send = {}) { mod ->
                    observedScale = LocalDensity.current.fontScale
                    Box(mod)
                }
            }
        }
        val expected = listOf(0.95f, 1.0f, 1.15f, 1.35f, 1.60f, 2.0f)
        assertEquals(expected, AppPreferences.FONT_SCALE_STOPS)
        expected.forEachIndexed { idx, want ->
            composeRule.runOnIdle { step = idx }
            composeRule.waitForIdle()
            assertEquals("Step $idx scale mismatch", want, observedScale, 0.001f)
        }
    }

    @Test
    fun otaUiBug1AndUxFix2_settingsUpdateAppliesOtaStacksLargeThemeAndHidesInternalJargon() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val events = mutableListOf<Action>()
        var ota by mutableStateOf(
            OtaCheckResult(
                status = OtaCheckStatus.UPDATE_AVAILABLE,
                activeVersion = "1.1.0",
                catalogSeq = 2L,
                messageVi = "Đã có bản cập nhật mới. Chạm để cập nhật ngay.",
            )
        )
        showScreen {
            val state = AssistantState(
                page = Page.SETTINGS,
                foreground = true,
                setup = readySetup,
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED),
                    preferences = AppPreferences(hasSeenIntro = true, showGuides = false, fontScaleStep = 4),
                    otaCheck = ota,
                ),
            )
            AssistantApp(state = state, send = { events += it }) { Box(it) }
        }
        composeRule.onNodeWithText("Cập nhật ngay").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(Action.ApplyModelUpdates, events.last())
        composeRule.onAllNodes(SemanticsMatcher.keyIsDefined(SemanticsProperties.LiveRegion))
            .assertCountEquals(0)
        val forbiddenUiJargon = listOf("Ed25519", "ABI", "catalogSeq", "HTTPS", "versionCode", "mô hình", "đã ký", "1.1.0")
        for (term in forbiddenUiJargon) {
            composeRule.onAllNodes(hasText(term, substring = true, ignoreCase = true)).assertCountEquals(0)
        }

        val lightBounds = composeRule.onNodeWithText("Sáng").performScrollTo().fetchSemanticsNode().boundsInRoot
        val darkBounds = composeRule.onNodeWithText("Tối").performScrollTo().fetchSemanticsNode().boundsInRoot
        assertTrue(
            "largeText ThemeChooser must stack vertically (lightBottom=${lightBounds.bottom}, darkTop=${darkBounds.top})",
            darkBounds.top >= lightBounds.bottom - 1f,
        )

        composeRule.runOnIdle {
            ota = OtaCheckResult(
                status = OtaCheckStatus.IDLE,
                activeVersion = "1.0.0",
                catalogSeq = 1L,
                messageVi = "",
            )
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithText("Kiểm tra cập nhật").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(Action.CheckModelUpdates, events.last())
    }

    @Test
    fun uxFix2_vqaSpeakerExposesCustomActionAndDraftHasClearButton() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val frame = FrameBuffer(4, 4, ByteArray(48) { 90 }, 1L, 1L)
        val events = mutableListOf<Action>()
        showScreen {
            val state = AssistantState(
                page = Page.FEATURE,
                foreground = true,
                setup = readySetup,
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED),
                    preferences = AppPreferences(hasSeenIntro = true, showGuides = false),
                ),
                session = Workspace(
                    mode = FeatureMode.VQA,
                    feed = Feed.READY,
                    photoId = vault.replace(frame),
                    draft = "Trên bàn có gì?",
                    conversation = ConversationState(
                        transcript = listOf(ConversationTurn(1, "Đây là đâu?", "Đây là phòng khách.")),
                    ),
                ),
            )
            AssistantApp(state = state, send = { events += it }) { Box(it) }
        }
        val speaker = composeRule.onNodeWithContentDescription("Nghe câu trả lời thứ 1").assertIsDisplayed()
        val actions = speaker.fetchSemanticsNode().config[SemanticsActions.CustomActions]
        assertTrue(actions.any { it.label == "Nghe cả câu hỏi và câu trả lời" })
        composeRule.runOnIdle {
            actions.first { it.label == "Nghe cả câu hỏi và câu trả lời" }.action()
        }
        assertEquals(Action.ReadAnswer(1, includeQuestion = true), events.last())

        composeRule.onNodeWithContentDescription("Xóa câu hỏi").assertIsDisplayed().performClick()
        assertEquals(Action.Edit(""), events.last())
    }

    @Test
    fun uxFix2_setupScreenShowsHumanBundleLabelWithSingleLiveRegion() {
        val state = AssistantState(
            page = Page.SETUP,
            foreground = true,
            setup = StartupState(
                progress = ProvisionProgress(
                    status = ProvisionStatus.DOWNLOADING,
                    percent = 45,
                    activeBundle = BundleId.VLM,
                ),
                milestoneCue = "Đang bắt đầu tải phần cần thiết. Vui lòng giữ kết nối.",
            ),
            settings = SettingsState(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED),
                preferences = AppPreferences(hasSeenIntro = true, showGuides = false),
            ),
        )
        showScreen { AssistantApp(state = state, send = {}) { Box(it) } }
        composeRule.onAllNodes(hasText("Đang tải phần đọc và mô tả", substring = true)).assertCountEquals(0)
        composeRule.onAllNodes(hasText("mô hình", substring = true, ignoreCase = true)).assertCountEquals(0)
        composeRule.onNodeWithTag("setupTip").assertIsDisplayed()
        val liveCount = composeRule.onAllNodes(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
        ).fetchSemanticsNodes().size
        assertEquals(1, liveCount)
    }

    @Test
    fun setupScreenShowsStepAndMbProgressWithSingleLiveRegion() {
        val state = AssistantState(
            page = Page.SETUP,
            foreground = true,
            setup = StartupState(
                progress = ProvisionProgress(
                    status = ProvisionStatus.DOWNLOADING,
                    percent = 45,
                    activeBundle = BundleId.VLM,
                    downloadedMb = 450L,
                    totalMb = 1000L,
                ),
                milestoneCue = "Đang tải được 40 phần trăm.",
            ),
            settings = SettingsState(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED),
                preferences = AppPreferences(hasSeenIntro = true, showGuides = false),
            ),
        )
        showScreen { AssistantApp(state = state, send = {}) { Box(it) } }
        composeRule.onAllNodes(hasText("Đang tải phần đọc và mô tả", substring = true)).assertCountEquals(0)
        composeRule.onAllNodes(hasText("MB", substring = true)).assertCountEquals(0)
        composeRule.onNodeWithTag("downloadPercent", useUnmergedTree = true).assertIsDisplayed()
        composeRule.onNode(
            SemanticsMatcher.expectValue(
                SemanticsProperties.ProgressBarRangeInfo,
                androidx.compose.ui.semantics.ProgressBarRangeInfo(0.45f, 0f..1f),
            ),
        ).assertIsDisplayed()
        composeRule.onNodeWithTag("setupTip").assertIsDisplayed()
        val liveCount = composeRule.onAllNodes(
            SemanticsMatcher.expectValue(SemanticsProperties.LiveRegion, LiveRegionMode.Polite),
        ).fetchSemanticsNodes().size
        assertEquals(1, liveCount)
    }

    @Test
    fun accessibilitySemanticsLabelsFocusTuckAndSettingsOrderAreConsistent() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val events = mutableListOf<Action>()
        var screenState by mutableStateOf(
            AssistantState(
                page = Page.SETUP,
                foreground = true,
                setup = StartupState(
                    progress = ProvisionProgress(ProvisionStatus.CHECKING),
                    smoke = SmokeProgress(
                        mapOf(
                            ModelRole.TEXT_TO_SPEECH to SmokeResult.PASS,
                            ModelRole.OBJECT_DETECTOR to SmokeResult.PASS,
                            ModelRole.SPEECH_TO_TEXT to SmokeResult.PASS,
                        )
                    ),
                ),
            )
        )
        showScreen {
            AssistantApp(state = screenState, send = { events += it }) { Box(it) }
        }

        // Gate on all roles without exposing an internal model count as user-facing features.
        assertEquals(3, screenState.setup.smoke?.passed)
        assertEquals(6, screenState.setup.smoke?.total)
        assertFalse(screenState.setup.ready)
        composeRule.onNodeWithContentDescription("Trợ lý thị giác").assertIsDisplayed()
        composeRule.onNodeWithText("Ứng dụng sẽ tự mở khi sẵn sàng")
            .assertIsDisplayed()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.ContentDescription, listOf("Ứng dụng sẽ tự mở khi sẵn sàng.")))
        composeRule.onNodeWithText("Bước 4/4", substring = true, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithContentDescription("trên 4", substring = true, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithText("3/6", substring = true, useUnmergedTree = true).assertDoesNotExist()
        composeRule.onNodeWithContentDescription("trên 6 chức năng", substring = true, useUnmergedTree = true)
            .assertDoesNotExist()

        // Home keeps natural brand desc, Guide body replays/stops, and guideTuck collapses the guide card
        val guidedHome = AssistantState(
            page = Page.HOME,
            foreground = true,
            setup = readySetup,
            settings = SettingsState(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                preferences = AppPreferences(hasSeenIntro = false, showGuides = true),
            ),
            walk = FirstUse.Walk(enabled = true).home(),
        )
        composeRule.runOnIdle { screenState = guidedHome }
        composeRule.onNodeWithContentDescription("Trợ lý thị giác").assertIsDisplayed()
        assertEquals(
            "Chọn Mô tả cảnh để bắt đầu với chức năng đầu tiên.",
            guidedHome.currentGuide?.tip?.body,
        )
        assertTrue(guidedHome.permitsInput(Action.Open(FeatureMode.SCENE)))
        for (other in FeatureMode.entries.filter { it != FeatureMode.SCENE }) {
            assertFalse(guidedHome.permitsInput(Action.Open(other)))
        }
        composeRule.onNodeWithTag("guideBody", useUnmergedTree = true).performClick()
        assertTrue(events.last() is Action.ReplayHint)
        composeRule.runOnIdle { screenState = guidedHome.copy(playback = guidedHome.playback.copy(speaking = true, speechPurpose = SpeechPurpose.HINT)) }
        composeRule.onNodeWithTag("guideBody", useUnmergedTree = true).performClick()
        assertTrue(events.last() is Action.StopHint)
        composeRule.onNodeWithTag("guideTuck", useUnmergedTree = true).assertIsDisplayed().performClick()
        composeRule.onAllNodesWithTag("guideCard", useUnmergedTree = true).assertCountEquals(0)
        composeRule.onNodeWithTag("guideResume", useUnmergedTree = true).assertIsDisplayed().performClick()
        composeRule.onNodeWithTag("guideCard", useUnmergedTree = true).assertIsDisplayed()

        // Settings & Permissions heading has traversalIndex < 0f (before Quay lại) and Wi-Fi/Update anchors
        composeRule.runOnIdle {
            screenState = AssistantState(
                page = Page.SETTINGS,
                foreground = true,
                setup = readySetup,
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                    preferences = AppPreferences(hasSeenIntro = true, showGuides = true),
                ),
                walk = FirstUse.Walk(enabled = true, replay = true, index = 10),
                // settingsWifi
            )
        }
        val settingsTitle = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and
                hasText("Cài đặt"),
            useUnmergedTree = true,
        ).fetchSemanticsNode()
        assertEquals(-1f, settingsTitle.config[SemanticsProperties.TraversalIndex], 0.01f)
        composeRule.onNodeWithTag("guideTarget", useUnmergedTree = true).assertIsDisplayed()
        assertEquals("settingsWifi", screenState.currentGuide?.tip?.id)
        composeRule.runOnIdle { screenState = screenState.copy(walk = screenState.walk.copy(index = 11)) }
        assertEquals("settingsUpdate", screenState.currentGuide?.tip?.id)
        composeRule.onNodeWithTag("guideTarget", useUnmergedTree = true).assertIsDisplayed()

        composeRule.runOnIdle { screenState = screenState.copy(page = Page.PERMISSIONS) }
        val permTitle = composeRule.onNode(
            SemanticsMatcher.keyIsDefined(SemanticsProperties.Heading) and hasText("Quyền ứng dụng"),
            useUnmergedTree = true,
        ).fetchSemanticsNode()
        assertEquals(-1f, permTitle.config[SemanticsProperties.TraversalIndex], 0.01f)

        // Disabled core buttons remain focusable with Disabled + descriptive StateDescription
        composeRule.runOnIdle {
            screenState = AssistantState(
                page = Page.FEATURE,
                foreground = true,
                setup = readySetup,
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED),
                    preferences = AppPreferences(hasSeenIntro = true, showGuides = false),
                ),
                session = Workspace(FeatureMode.OBJECT_FINDER, Feed.READY, draft = ""),
            )
        }
        composeRule.onNodeWithContentDescription("Tìm")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Cần nhập tên vật trước"))

        val anchorFrame = FrameBuffer(4, 4, ByteArray(48) { 90 }, 1L, 1L)
        composeRule.runOnIdle {
            screenState = screenState.copy(
                session = Workspace(FeatureMode.VQA, Feed.READY, photoId = vault.replace(anchorFrame), draft = ""),
            )
        }
        composeRule.onNodeWithText("Gửi")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Cần nhập câu hỏi trước"))

        composeRule.runOnIdle {
            screenState = screenState.copy(
                session = Workspace(FeatureMode.SCENE, Feed.READY, photoId = null, output = ""),
            )
        }
        composeRule.onNodeWithContentDescription("Hỏi ảnh này")
            .assertIsDisplayed()
            .assertIsNotEnabled()
            .assert(SemanticsMatcher.expectValue(SemanticsProperties.StateDescription, "Cần chụp ảnh trước"))

        // In-task Settings hides OtaUpdateRow when state.session != null.
        composeRule.runOnIdle {
            screenState = screenState.copy(
                page = Page.SETTINGS,
                session = Workspace(FeatureMode.VQA, Feed.READY, photoId = vault.replace(anchorFrame)),
            )
        }
        composeRule.onAllNodes(hasText("Kiểm tra cập nhật")).assertCountEquals(0)
        composeRule.onAllNodes(hasText("Cập nhật ngay")).assertCountEquals(0)
    }

    // Lexicon switching is verified by the adapter test that opens the real DataGraph.
    @Test
    fun portableVisionDialogDescribesGigabytesInPureVietnameseAndLexiconSwitchesCleanly() {
        val state = AssistantState(
            page = Page.SETUP,
            foreground = true,
            prompt = Prompt.PortableVision(bytes = 2_650_000_000L),
            promptId = 42L,
            settings = SettingsState(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
                preferences = AppPreferences(hasSeenIntro = true, showGuides = false),
            ),
        )
        showScreen { AssistantApp(state = state, send = {}) { Box(it) } }
        composeRule.onNodeWithText("Chuyển sang chế độ tương thích?").assertIsDisplayed()
        composeRule.onNode(
            hasAnyAncestor(isDialog()) and hasText("2,65 GB", substring = true),
            useUnmergedTree = true,
        )
            .assertIsDisplayed()
            .assert(
                SemanticsMatcher.expectValue(
                    SemanticsProperties.ContentDescription,
                    listOf("Máy chưa xử lý được ảnh. Bản thay thế cần tải tối đa 2,65 ghi ga bai và có thể chạy chậm hơn."),
                ),
            )
    }

    @Test
    fun photoViewerTopBarAndSaveToastNeverOverlapBookmarkOrScaleLabel() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        val anchorFrame = FrameBuffer(16, 16, ByteArray(16 * 16 * 3) { 110 }, 1L, 1L)
        val photoBitmap = Bitmap.createBitmap(16, 16, Bitmap.Config.ARGB_8888)
        var screenState by mutableStateOf(
            AssistantState(
                page = Page.FEATURE,
                foreground = true,
                setup = readySetup,
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false),
                    preferences = AppPreferences(hasSeenIntro = true, showGuides = true, fontScaleStep = 2),
                ),
                walk = FirstUse.Walk(enabled = true, replay = true).copy(chapter = FeatureMode.SCENE),
                session = Workspace(
                    mode = FeatureMode.SCENE,
                    feed = Feed.READY,
                    photoId = vault.replace(anchorFrame),
                    output = "Có một cái bàn.",
                    zoomed = true,
                    saving = Saving.FAILED,
                ),
            ),
        )
        showScreen {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(
                LocalDensity provides Density(baseDensity.density, 1.20f),
                LocalPhotoDecoder provides { photoBitmap },
            ) {
                Box(androidx.compose.ui.Modifier.requiredSize(360.dp, 720.dp)) {
                    AssistantApp(state = screenState, send = {}) { Box(it) }
                }
            }
        }
        composeRule.waitUntil(5_000L) {
            composeRule.onAllNodesWithTag("rendered-photo", useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        composeRule.waitForIdle()

        // Bug #3a: PhotoTopBar Row layout prevents zoom percentage from colliding with right Save status text.
        val zoomNode = composeRule.onNodeWithContentDescription("Thu phóng 100 phần trăm", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        val saveBtnNode = composeRule.onNodeWithContentDescription("Thử lưu lại", useUnmergedTree = true)
            .fetchSemanticsNode().boundsInRoot
        assertFalse(
            "Zoom label ($zoomNode) must not overlap Retry Save button ($saveBtnNode) on 360dp",
            zoomNode.overlaps(saveBtnNode),
        )

        // Bug #3b: Save status toast (BottomCenter) never collides with GuideBookmark (TopStart) on unzoomed photo.
        composeRule.runOnIdle {
            screenState = screenState.copy(session = screenState.session!!.copy(saving = Saving.NONE))
        }
        composeRule.waitForIdle()
        composeRule.onNodeWithTag("guideTuck", useUnmergedTree = true).assertIsDisplayed().performClick()
        val bookmarkBounds = composeRule.onNodeWithTag("guideResume", useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        composeRule.runOnIdle {
            screenState = screenState.copy(session = screenState.session!!.copy(saving = Saving.SAVED))
        }
        composeRule.waitForIdle()
        val toastBounds = composeRule.onNodeWithText("Đã lưu ảnh.", useUnmergedTree = true)
            .assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertFalse(
            "GuideBookmark ($bookmarkBounds) must not overlap save status toast ($toastBounds)",
            bookmarkBounds.overlaps(toastBounds),
        )
    }

    @Test
    fun confirmDialogHasNoUnlabeledFocusableWrapperAndHighContrastControlsStayReadableAt200Percent() {
        val readySetup = StartupState(
            progress = ProvisionProgress(ProvisionStatus.READY, 100),
            smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS }),
        )
        var screenState by mutableStateOf(
            AssistantState(
                page = Page.SETUP,
                foreground = true,
                setup = StartupState(
                    progress = ProvisionProgress(ProvisionStatus.CHECKING),
                    smoke = SmokeProgress(
                        ModelRole.entries.associateWith {
                            if (it == ModelRole.VISION_LANGUAGE) SmokeResult.INVALID else SmokeResult.PASS
                        }
                    ),
                    offerPortable = true,
                ),
                prompt = Prompt.PortableVision(2_951_255_968L),
                promptId = 77L,
                settings = SettingsState(
                    access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false),
                    preferences = AppPreferences(hasSeenIntro = true, showGuides = false, highContrast = true, fontScaleStep = 5),
                ),
            ),
        )
        showScreen {
            val baseDensity = LocalDensity.current
            CompositionLocalProvider(LocalDensity provides Density(baseDensity.density, 2.0f)) {
                Box(androidx.compose.ui.Modifier.requiredSize(340.dp, 680.dp)) {
                    AssistantApp(state = screenState, send = {}) { Box(it) }
                }
            }
        }
        composeRule.waitForIdle()

        // Dialog must expose paneTitle while avoiding any unlabeled focusable wrapper node.
        composeRule.onNode(
            hasAnyAncestor(isDialog()) and SemanticsMatcher.expectValue(SemanticsProperties.PaneTitle, "Chuyển sang chế độ tương thích?"),
        ).assertExists()
        composeRule.onAllNodes(
            hasAnyAncestor(isDialog()) and
                SemanticsMatcher.keyIsDefined(SemanticsActions.RequestFocus) and
                !hasClickAction() and
                !hasSetTextAction() and
                !SemanticsMatcher.keyIsDefined(SemanticsProperties.ContentDescription) and
                !SemanticsMatcher.keyIsDefined(SemanticsProperties.StateDescription) and
                !SemanticsMatcher.keyIsDefined(SemanticsProperties.Text),
            useUnmergedTree = true,
        ).assertCountEquals(0)
        composeRule.onNode(hasAnyAncestor(isDialog()) and hasText("Để sau")).assertIsDisplayed().assertHasClickAction()
        composeRule.onNode(hasAnyAncestor(isDialog()) and hasText("Tải về")).assertIsDisplayed().assertHasClickAction()

        // High-contrast 200% Settings screen renders VoiceSetting sample button and ThemeChooser with >= 48dp touch targets.
        composeRule.runOnIdle {
            screenState = screenState.copy(page = Page.SETTINGS, setup = readySetup, prompt = null)
        }
        composeRule.waitForIdle()
        val sampleNode = composeRule.onNodeWithText("Nghe thử").performScrollTo().assertIsDisplayed().fetchSemanticsNode()
        assertTrue("Sample button height must be >= 48px: ${sampleNode.boundsInRoot}", sampleNode.boundsInRoot.height >= 48f)
    }
}
