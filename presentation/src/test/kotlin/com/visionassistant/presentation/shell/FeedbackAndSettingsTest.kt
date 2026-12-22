package com.visionassistant.presentation.shell

import com.visionassistant.application.api.Tone
import com.visionassistant.domain.finder.TargetLexiconMatch
import com.visionassistant.domain.finder.FinderRequest
import androidx.compose.ui.semantics.ProgressBarRangeInfo
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.SpeechPurpose
import com.visionassistant.application.api.Instructions
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.ResultText
import com.visionassistant.application.api.SmokeProgress
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.domain.finder.GuidanceUpdate
import com.visionassistant.domain.finder.SpatialZone
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.ThemeMode
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.vision.IqaIssue
import com.visionassistant.domain.vision.RectNorm
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

class FeedbackAndSettingsTest : ScreenContract() {
    @Test fun presentsProgressErrorsGuidanceAndRealOutputTypes() {
        host()
        for (status in ProvisionStatus.entries) {
            render("load-" + status.name.lowercase(java.util.Locale.ROOT),
                AssistantState(setup = StartupState(ProvisionProgress(status, 62, requiredMb = 3220, availableMb = 1990))))
        }
        render("permissions", home.copy(
            page = Page.PERMISSIONS,
            settings = home.settings.copy(access = DeviceAccess(Access.GRANTED, Access.BLOCKED)),
        ))
        render("settings-dark", home.copy(
            page = Page.SETTINGS,
            settings = home.settings.copy(
                preferences = home.settings.preferences.copy(themeMode = ThemeMode.DARK, showGuides = false),
            ),
        ))
        val proof = ModelRole.entries.associateWith { SmokeResult.PASS }
        val testing = StartupState(smoke = SmokeProgress(proof - ModelRole.VISION_LANGUAGE))
        render("smoke", home.copy(setup = testing))
        rule.onNodeWithText("Sắp xong rồi").assertIsDisplayed()
        rule.onNodeWithText("mô hình", substring = true).assertDoesNotExist()
        rule.onNodeWithText("chạy thử", substring = true).assertDoesNotExist()
        rule.onNodeWithContentDescription("Cài đặt").assertDoesNotExist()
        val invalid = SmokeProgress(proof + (ModelRole.VISION_LANGUAGE to SmokeResult.INVALID))
        render("smoke-failed", home.copy(setup = testing.copy(smoke = invalid, offerPortable = true)))
        rule.onNodeWithText("Thử lại").performClick()
        assertEquals(Action.RetrySetup, events.last())
        rule.onNodeWithText("Dùng chế độ tương thích").performScrollTo().performClick()
        assertEquals(Action.OfferPortable, events.last())
        rule.onNodeWithText("Dùng chức năng đã sẵn sàng").assertDoesNotExist()
        val low = SmokeProgress(proof + (ModelRole.VISION_LANGUAGE to SmokeResult.RESOURCES))
        render("smoke-memory", home.copy(setup = testing.copy(smoke = low)))
        rule.onNodeWithText("Dùng chế độ tương thích").assertDoesNotExist()
        rule.onNodeWithText("Thử lại").performScrollTo().assertIsDisplayed()
        val scene = Workspace(FeatureMode.SCENE, feed = Feed.READY)
        val page = home.copy(page = Page.FEATURE, session = scene)
        render("no-permission", page.copy(settings = page.settings.copy(access = DeviceAccess())))
        render("no-camera", page.copy(settings = page.settings.copy(access = DeviceAccess(camera = Access.UNAVAILABLE))))
        rule.onNodeWithContentDescription("Trang chủ").performClick()
        assertEquals(Action.Back, events.last())
        render("no-guides", page.copy(
            settings = page.settings.copy(
                preferences = home.settings.preferences.copy(showGuides = false),
            ),
        ))
        rule.onNodeWithTag("result").assertDoesNotExist()
        render("dark-guide", page.copy(
            settings = page.settings.copy(
                preferences = home.settings.preferences.copy(themeMode = ThemeMode.DARK),
            ),
        ))
        render("contrast-guide", page.copy(
            settings = page.settings.copy(
                preferences = home.settings.preferences.copy(highContrast = true),
            ),
        ))
        render("failed", page.copy(session = scene.copy(feed = Feed.FAILED)))
        render("thinking", page.copy(session = scene.copy(operation = Operation.INFERRING)))
        render("blur", page.copy(session = scene.copy(notification = WorkspaceNotice.Message(Instructions.quality(IqaIssue.LOW_DETAIL)))))
        render("scene-result", page.copy(session = scene.copy(photoId = frame, output = "Một chiếc bàn gỗ nằm trước ghế sofa. Cửa sổ ở bên phải.")))
        rule.onNodeWithContentDescription("Hỏi ảnh này").performClick()
        assertEquals(Action.AskThisImage, events.last())
        rule.onNodeWithTag("viewfinder").assertDoesNotExist()
        rule.onNodeWithTag("result-image").assertIsDisplayed()
        rule.onNodeWithContentDescription("Xem toàn bộ ảnh").performClick()
        assertEquals(Action.TogglePhoto, events.last())
        rule.runOnIdle { screen = page.copy(session = scene.copy(output = "Không có ảnh.")) }
        rule.onNodeWithContentDescription("Hỏi ảnh này").assertIsNotEnabled()
        rule.runOnIdle { screen = page.copy(setup = StartupState(ProvisionProgress(ProvisionStatus.CHECKING)),
            session = scene.copy(mode = FeatureMode.CURRENCY, photoId = frame, output = "Chưa xác định được số tiền.")) }
        rule.onNodeWithContentDescription("Hỏi ảnh này").assertDoesNotExist()
        render("ocr-result", page.copy(session = scene.copy(mode = FeatureMode.OCR, photoId = photo(bitmap("ocr")),
            output = "THƯ VIỆN\nThông báo\nGiờ mở cửa\n8:00 – 17:00\nHằng ngày\nVui lòng giữ trật tự khi vào thư viện.")))
        render("sign-result", page.copy(session = unknownSign()))
        render("money-result", page.copy(session = moneyState()))
        render("money-partial", page.copy(session = moneyState(partial = true)))
        for ((name, image) in listOf("scene" to frame, "ocr" to photo(bitmap("ocr")),
            "sign" to photo(bitmap("sign")), "money" to photo(bitmap("money")))) {
            render("ask-$name", page.copy(session = Workspace(FeatureMode.VQA, photoId = image, feed = Feed.READY)))
            rule.onNodeWithTag("viewfinder").assertDoesNotExist()
            rule.onNodeWithContentDescription("Câu hỏi về ảnh").assertIsDisplayed()
        }
        val finder = scene.copy(
            mode = FeatureMode.OBJECT_FINDER,
            draft = "máy tính xách tay",
            search = scene.search.copy(request = FinderRequest.Track(TargetLexiconMatch(63, "máy tính xách tay", "laptop", "máy tính xách tay"))),
        )
        render("finder-ready", page.copy(session = finder))
        rule.onNodeWithContentDescription("Tìm máy tính xách tay").assertExists()
        rule.onNodeWithContentDescription("Bước 1.", substring = true).assertDoesNotExist()
        render("finder-stopped", page.copy(session = finder.copy(search = finder.search.copy(stopTone = Tone.NORMAL), notification = WorkspaceNotice.Message("Đã dừng tìm."))))
        val hint = GuidanceUpdate("máy tính xách tay", SpatialZone.LEFT, true, false, .18f,
            RectNorm(.004f, .19f, .34f, .50f), .8f, 1, false, 15)
        render("finder-result", page.copy(session = finder.copy(
            operation = Operation.FINDING,
            search = finder.search.copy(guidance = hint),
            output = ResultText.guidance(hint),
        )))
        rule.onNodeWithContentDescription("Dừng tìm").performClick()
        assertEquals(Action.StopFinding, events.last())
    }

    @Test fun largeTextReachesEntireTargetsAfterScrolling() {
        host()
        rule.runOnIdle { scale = 2f; w = 320; h = 568 }
        fun fullyVisible(text: String) {
            val target = rule.onNodeWithText(text).performScrollTo().assertIsDisplayed().fetchSemanticsNode()
            val bounds = target.boundsInRoot
            assertTrue(text, bounds.width >= 48 && bounds.height >= 48)
            assertTrue(text, bounds.height + 1 >= target.size.height)
        }
        fullyVisible("Tìm vật thể")
        fullyVisible("Đọc biển báo")
        rule.runOnIdle { screen = home.copy(page = Page.SETTINGS) }
        listOf("Tốc độ đọc", "Sáng", "Tối", "Tự động", "Cỡ chữ", "Tương phản cao",
            "Xem lại hướng dẫn", "Quyền ứng dụng").forEach(::fullyVisible)
    }

    @Test fun speedTrialIsReachableAndWithdrawsWhenTheReaderTakesOver() {
        host()
        val normal = home.copy(
            page = Page.SETTINGS,
            settings = home.settings.copy(
                access = home.settings.access.copy(touchExploration = false),
            ),
        )
        rule.runOnIdle { screen = normal }
        rule.onNodeWithText("Nghe thử").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(Action.SampleVoice, events.last())
        rule.runOnIdle { screen = normal.copy(playback = normal.playback.copy(speaking = true, speechPurpose = SpeechPurpose.SAMPLE)) }
        rule.onNodeWithText("Dừng nghe").performScrollTo().assertIsDisplayed().performClick()
        assertEquals(Action.SampleVoice, events.last())
        rule.runOnIdle { screen = home.copy(page = Page.SETTINGS) }
        rule.onNodeWithText("Nghe thử").assertDoesNotExist()
        rule.onNodeWithText("Dừng nghe").assertDoesNotExist()
        rule.onNodeWithText("Trình đọc màn hình có tốc độ riêng.").performScrollTo().assertIsDisplayed()
        rule.onNodeWithText("Tốc độ đọc").performSemanticsAction(SemanticsActions.SetProgress) { it(Float.NaN) }
        assertTrue(events.last() !is Action.SetSpeed)
        rule.runOnIdle { w = 320; h = 420; scale = 2f; screen = normal }
        val trial = rule.onNodeWithText("Nghe thử").performScrollTo().assertIsDisplayed().fetchSemanticsNode()
        assertTrue(trial.boundsInRoot.height >= 48f && trial.boundsInRoot.width >= 48f)
    }

    @Test fun stepsAcceptDragTapAndAccessibilityProgress() {
        host()
        rule.runOnIdle { screen = home.copy(page = Page.SETTINGS) }
        val speed = rule.onNodeWithText("Tốc độ đọc").assertIsDisplayed()
        val size = rule.onNodeWithText("Cỡ chữ").assertIsDisplayed()
        speed.performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        assertEquals(Action.SetSpeed(AppPreferences.SPEECH_SPEED_STOPS.last()), events.last())
        size.performSemanticsAction(SemanticsActions.SetProgress) { it(4f) }
        assertEquals(Action.SetSize(4), events.last())
        size.performSemanticsAction(SemanticsActions.SetProgress) { it(5f) }
        assertEquals(Action.SetSize(5), events.last())
        size.performSemanticsAction(SemanticsActions.SetProgress) { it(0f) }
        assertEquals(Action.SetSize(0), events.last())
        // A partly visible group can expose only its label. Bring the rail itself into the viewport.
        size.performScrollTo()
        rule.waitForIdle()
        val visible = size.fetchSemanticsNode().boundsInRoot.height
        assertTrue("size rail is clipped at $visible px", visible >= 90 * rule.density.density)
        size.performTouchInput { click(androidx.compose.ui.geometry.Offset(width - 30f, height - 22f)) }
        assertEquals(Action.SetSize(5), events.last())
        val beforeDrag = events.count { it is Action.SetSize }
        size.performTouchInput {
            val y = height - 22f
            swipe(androidx.compose.ui.geometry.Offset(width - 36f, y),
                androidx.compose.ui.geometry.Offset(48f, y), durationMillis = 350L)
        }
        assertEquals(Action.SetSize(0), events.last())
        assertEquals(beforeDrag + 1, events.count { it is Action.SetSize })
        rule.onNodeWithText("Hướng dẫn từng bước").performScrollTo().performClick()
        assertEquals(Action.ToggleGuides, events.last())
    }

    @Test
    @Config(sdk = [35], qualifiers = "vi-rVN-w960dp-h1024dp-mdpi", application = android.app.Application::class)
    fun setupTrackAndTipsStayInPlaceAndTheRetryIsUsable() {
        host()
        val layouts = listOf(Triple(320,420,1.18f), Triple(320,568,2f), Triple(390,844,1f), Triple(360,640,1.3f),
            Triple(568,320,1f), Triple(640,360,1.18f), Triple(844,390,1f))
        val errors = mutableListOf<String>()
        for ((width, height, font) in layouts) {
            rule.runOnIdle { w=width; h=height; scale=font }
            fun setup(status: ProvisionStatus, pct: Int=62) =
                AssistantState(setup=StartupState(ProvisionProgress(status,pct)))
            render("initial-$height-progress",setup(ProvisionStatus.DOWNLOADING))
            val surface = rule.onNodeWithTag("canvas").fetchSemanticsNode().boundsInRoot
            fun track() = rule.onNode(SemanticsMatcher.expectValue(SemanticsProperties.ProgressBarRangeInfo,ProgressBarRangeInfo(.62f,0f..1f)))
            val before=track().assertIsDisplayed().fetchSemanticsNode().boundsInRoot
            val tip=rule.onNodeWithTag("setupTip",useUnmergedTree=true).fetchSemanticsNode()
            val live=tip.config.getOrNull(SemanticsProperties.LiveRegion)
            val center=before.center.x-surface.center.x
            rule.mainClock.advanceTimeBy(6330)
            val after=track().fetchSemanticsNode().boundsInRoot
            val drift=after.top-before.top
            render("initial-$height-retry",setup(ProvisionStatus.NETWORK_ERROR))
            val action=rule.onNodeWithText("Tải lại").performScrollTo().assertIsDisplayed().assertHasClickAction()
            val btn=action.fetchSemanticsNode().boundsInRoot
            action.performClick()
            assertEquals(Action.RetrySetup,events.last())
            val row=listOf(width,height,font,62,before.width,before.height,center,before.top-surface.top,drift,live!=null,btn.width,btn.height).joinToString("\t")
            if (kotlin.math.abs(center)>.51f || kotlin.math.abs(drift)>.6f || live!=null ||
                btn.width<47.98f || btn.height<47.98f) errors+=row
        }
        assertTrue(errors.joinToString("\n"),errors.isEmpty())
    }

}
