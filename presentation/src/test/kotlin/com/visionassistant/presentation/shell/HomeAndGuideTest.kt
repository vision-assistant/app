package com.visionassistant.presentation.shell

import android.graphics.Bitmap
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.semantics.getOrNull
import androidx.compose.ui.test.*
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.LightingAlert
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.SettingsState
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.WorkspaceNotice
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.port.storage.Saving
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ThemeMode
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.vision.CameraLight
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.robolectric.annotation.Config

class HomeAndGuideTest : ScreenContract() {
    @Config(sdk = [35], qualifiers = "vi-rVN-w960dp-h1024dp-mdpi", application = android.app.Application::class)
    @Test fun orientationAndReplayAreReachableWithOrWithoutExploration() {
        host()
        for ((width, height, font) in listOf(Triple(390,844,1f), Triple(320,568,2f), Triple(568,320,1f))) {
            rule.runOnIdle { w = width; h = height; scale = font }
            val base = guided()
            for (i in 0..6) {
                val model = base.copy(walk = base.walk.copy(overview = i))
                render("orientation-$i", model)
                val bounds = rule.onNodeWithTag("guideTarget", useUnmergedTree = true).assertIsDisplayed()
                    .fetchSemanticsNode().boundsInRoot
                val card = rule.onNodeWithTag("guideCard", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                assertFalse("$width step $i $bounds / $card", bounds.overlaps(card))
                rule.onNodeWithTag("guideNext").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
                assertEquals(checkNotNull(model.currentGuide).advance(), events.last())
            }
            for (mode in FeatureMode.entries) {
                val session = Workspace(mode, feed = Feed.READY)
                val model = home.copy(page = Page.FEATURE, session = session, light = CameraLight.OFF,
                    settings = home.settings.copy(preferences = home.settings.preferences.copy(showGuides = false),
                        access = home.settings.access.copy(touchExploration = true)))
                render("help-${mode.name}", model)
                val book = rule.onNodeWithTag("modeGuide").assertIsDisplayed()
                    .assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp)
                val light = rule.onNodeWithTag("rear-light").fetchSemanticsNode().boundsInRoot
                assertFalse(book.fetchSemanticsNode().boundsInRoot.overlaps(light))
                book.performClick()
                assertEquals(Action.OpenModeGuide(mode, session.bindGeneration), events.last())
                val help = model.copy(walk = FirstUse.Walk(enabled = true, local = true, replay = true,
                    modeIntro = true, chapter = mode))
                render("replay-${mode.name}", help)
                rule.onNodeWithTag("modeGuide").assertDoesNotExist()
                rule.onNodeWithTag("guideNext").assertIsDisplayed()
            }
        }
    }

    @Config(sdk = [35], qualifiers = "vi-rVN-w960dp-h1024dp-mdpi", application = android.app.Application::class)
    @Test fun everyHomeHintIsAttachedToTheChosenTileOrSettings() {
        host()
        for ((width, height, font) in listOf(Triple(390,844,1f), Triple(320,568,2f), Triple(568,320,1f))) {
            rule.runOnIdle { w = width; h = height; scale = font }
            for (exploring in listOf(true, false)) {
                val prefs = home.settings.copy(access = home.settings.access.copy(touchExploration = exploring))
                for (index in 0..6) {
                    val current = guided(index = index).copy(settings = prefs)
                    rule.runOnIdle { screen = current }
                    rule.waitForIdle()
                    val target = rule.onNodeWithTag("guideTarget", useUnmergedTree = true)
                    target.assertIsDisplayed()
                    val a = target.fetchSemanticsNode().boundsInRoot
                    val b = rule.onNodeWithTag("guideCard", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
                    val hGap = maxOf(a.left - b.right, b.left - a.right)
                    val vGap = maxOf(a.top - b.bottom, b.top - a.bottom)
                    val near = hGap in 12f..18f && vGap < 0 || vGap in 12f..18f && hGap < 0
                    assertTrue("Detached hint for $index at $width, reader=$exploring, $a / $b", near)
                    if (exploring) checkScreen("home-step-$index")
                }
            }
        }
    }

    @Test fun guidanceLocksTouchAndAccessibilityEvenWhenTucked() {
        host()
        val live = Workspace(FeatureMode.SCENE, feed = Feed.READY)
        val camera = guided(live).copy(light = CameraLight.OFF)
        render("locked", camera)
        val lamp = rule.onNodeWithTag("rear-light")
        val settings = rule.onNodeWithContentDescription("Tự đọc kết quả")
        lamp.assertIsNotEnabled()
        settings.assertIsNotEnabled()
        events.clear()
        lamp.performTouchInput { click() }
        settings.performTouchInput { longClick() }
        rule.onNodeWithContentDescription("Quay lại").performTouchInput { click() }
        assertTrue(events.none { it is Action.ChangeLight || it == Action.Back || it == Action.ToggleAutomatic || it == Action.Settings })
        rule.onNodeWithTag("guideTuck").performClick()
        lamp.assertIsNotEnabled().performTouchInput { click() }
        rule.onNodeWithTag("guideResume").performClick()
        assertTrue(events.none { it is Action.ChangeLight })
        rule.onNodeWithContentDescription("Chụp").assertIsEnabled()
        val shutter = camera.copy(walk = camera.walk.copy(index = 0))
        render("locked-shutter", shutter)
        assertEquals("scene", requireNotNull(shutter.currentGuide).tip.id)
        rule.onNodeWithContentDescription("Chụp").assertIsEnabled().performClick()
        assertEquals(Action.Capture, events.last())
        val lit = camera.copy(walk = camera.walk.copy(index = 4))
        render("locked-lamp", lit)
        rule.onNodeWithContentDescription("Chụp").assertIsEnabled()
        rule.onNodeWithTag("guideNext").assertWidthIsAtLeast(48.dp).assertHeightIsAtLeast(48.dp).performClick()
        assertEquals(Action.NextHint(requireNotNull(lit.currentGuide).address), events.last())
        render("locked-home", guided())
        rule.onNodeWithText("Tìm vật thể").assertIsNotEnabled()
        rule.onNodeWithContentDescription("Cài đặt").assertIsNotEnabled()
        rule.onNodeWithText("Mô tả cảnh").assertIsEnabled().performTouchInput { click() }
        assertEquals(Action.Open(FeatureMode.SCENE), events.last())
        render("locked-dialog", camera.copy(prompt = Prompt.SkipGuide, promptId = 24))
        rule.onNode(hasText("Tiếp tục") and hasAnyAncestor(isDialog())).performClick()
        assertEquals(Action.DismissPrompt(24L), events.last())
    }

    @Test fun firstUseAndErrorScreensAtSystemMagnification() {
        host()
        render("live-home", guided())
        val copy = rule.onNodeWithTag("guideCopy", useUnmergedTree = true).fetchSemanticsNode()
        val scroll = copy.config[SemanticsProperties.VerticalScrollAxisRange]
        assertEquals("The full welcome must fit at 390 × 844", 0f, scroll.maxValue(), 0f)
        val dark = home.settings.preferences.copy(themeMode = ThemeMode.DARK)
        render("home-night", home.copy(settings = home.settings.copy(preferences = dark)))
        render("intro-night", guided().copy(settings = home.settings.copy(preferences = dark)))
        render("start-night", AssistantState(
            settings = SettingsState(preferences = dark),
            setup = StartupState(ProvisionProgress(ProvisionStatus.DOWNLOADING, 58)),
        ))
        render("failure-night", AssistantState(
            settings = SettingsState(preferences = dark),
            setup = StartupState(ProvisionProgress(ProvisionStatus.INTEGRITY_ERROR)),
        ))
        render("settings-night", guided().copy(page = Page.SETTINGS, settings = home.settings.copy(preferences = dark)))
        val live = Workspace(FeatureMode.SCENE,feed=Feed.READY)
        val firstScene = guided(live).copy(light = CameraLight.OFF)
        render("live-scene-first", firstScene)
        val first = requireNotNull(firstScene.currentGuide).address
        assertEquals("scene", first.step)
        val actions = rule.onNodeWithTag("guideTarget").fetchSemanticsNode().config
            .getOrNull(SemanticsActions.CustomActions).orEmpty()
        rule.runOnIdle { actions.single { it.label == "Nghe lại hướng dẫn này" }.action() }
        assertEquals(Action.ReplayHint(first), events.last())
        rule.runOnIdle { actions.single { it.label == "Hướng dẫn tiếp theo" }.action() }
        assertEquals(Action.NextHint(first), events.last())
        rule.runOnIdle { actions.single { it.label == "Bỏ qua hướng dẫn" }.action() }
        assertEquals(Action.CloseHints(first), events.last())
        val firstCamera = guided(live, 4).copy(light = CameraLight.OFF)
        render("live-light", firstCamera)
        assertEquals("lamp", requireNotNull(firstCamera.currentGuide).address.step)
        rule.onNodeWithTag("rear-light").assertIsDisplayed().assertIsOff().performClick()
        assertEquals(Action.ChangeLight(live.bindGeneration, true), events.last())
        render("live-light-on", firstCamera.copy(light = CameraLight.ON))
        rule.onNodeWithTag("rear-light").assertIsOn().performClick()
        assertEquals(Action.ChangeLight(live.bindGeneration, false), events.last())
        val warning = "Chưa bật được đèn. Hãy thử lại hoặc tăng ánh sáng."
        render("live-light-error", firstCamera.copy(session = live.copy(lightingAlert = LightingAlert.SWITCH,
            notification = WorkspaceNotice.Message(warning), noticeTone = Tone.WARNING)))
        rule.onNodeWithTag("rear-light").assertIsEnabled().assertIsOff()
        rule.onNodeWithTag("guidePrevious").assertIsDisplayed()
        rule.onNodeWithTag("guideSkip").assertIsDisplayed()
        rule.onNodeWithTag("guideTuck").assertIsDisplayed()
        rule.onNodeWithTag("guideBody").assertContentDescriptionEquals(warning)
        rule.onNodeWithTag("result").assertDoesNotExist()
        render("live-listen", guided(live, 1).copy(light = CameraLight.OFF))
        val shutter = firstScene.copy(walk = firstScene.walk.copy(index = 0))
        assertEquals("scene", requireNotNull(shutter.currentGuide).tip.id)
        render("live-scene", shutter)
        rule.onNodeWithTag("guideTarget").assertIsDisplayed().assertHasClickAction().performClick()
        assertEquals(Action.Capture, events.last())
        render("live-info",guided(live.copy(photoId=frame,output="Một chiếc bàn gỗ cạnh ghế.")))
        render("live-chat", guided(chat))
        render("live-turn", guided(chat,2))
        render("live-ask", guided(chat.copy(conversation = chat.conversation.copy(transcript=emptyList()), output="")))
        render("live-zoom", guided(chat.copy(zoomed=true)))
        render("live-finder", guided(Workspace(FeatureMode.OBJECT_FINDER, feed=Feed.READY)))
        val main = home.copy(page = Page.FEATURE, session = chat)
        val amount = moneyState()
        val fail = main.copy(session = chat.copy(
            noticeTone = Tone.ERROR,
            notification = WorkspaceNotice.Message("Chưa nhận được kết quả."),
            conversation = chat.conversation.copy(failedQuestion = "Đây là phòng nào?"),
            draft = "Bên trái có ai không?",
            output = "",
        ))
        render("retry-turn", fail)
        rule.onNodeWithContentDescription("Gửi lại câu hỏi.", substring = true).performClick()
        assertEquals(Action.RetryFailedQuestion, events.last())
        rule.onNodeWithContentDescription("Nghe câu hỏi đang soạn").performClick()
        assertEquals(Action.ToggleSpeech, events.last())
        for ((width, height, font) in listOf(Triple(320,568,2f), Triple(360,640,1.3f), Triple(412,915,1f))) {
            rule.runOnIdle { scale = font; w = width; h = height }
            render("access-home", home)
            render("access-config", home.copy(page = Page.SETTINGS))
            render("access-perms", home.copy(page = Page.PERMISSIONS))
            render("access-intro", guided())
            render("access-chat", main)
            rule.onNodeWithContentDescription("Câu hỏi về ảnh").assertIsDisplayed()
            render("access-mic", main.copy(playback = main.playback.copy(voice = Voice.LISTENING)))
            render("access-failure", fail)
            rule.onNodeWithContentDescription("Gửi lại câu hỏi.", substring = true).assertIsDisplayed()
            rule.onNodeWithTag("transcript").performScrollToIndex(1)
            rule.onNodeWithContentDescription("Nghe câu trả lời thứ 1").assertIsDisplayed().performClick()
            assertEquals(Action.ReadAnswer(1), events.last())
            rule.onNodeWithContentDescription("Câu hỏi về ảnh").assertIsDisplayed()
            render("access-amount", main.copy(session = amount))
            render("access-old", main.copy(session = amount.copy(previousResult = true,
                noticeTone = Tone.WARNING, notification = WorkspaceNotice.Message("Ảnh bị mờ. Vẫn giữ ảnh trước."))))
            render("access-finder", main.copy(session = Workspace(FeatureMode.OBJECT_FINDER, feed = Feed.READY,
                draft = "Chiếc cốc màu xanh bên phải")))
            render("access-viewer", main.copy(session = chat.copy(zoomed = true, saving = Saving.FAILED)))
        }
    }

    // Exercise the same animator switch the operating system supplies to the app.
    private class SystemAnimations : org.robolectric.shadows.ShadowValueAnimator() {
        fun reduced(still: Boolean) { setDurationScale(if (still) 0f else 1f) }
    }

    @Test fun movingBorderChangesRealPixelsExceptWhenMotionIsReduced() {
        host()
        for ((strong, still) in listOf(false to false, true to false, false to true, true to true)) {
            SystemAnimations().reduced(still)
            val model = guided().copy(
                settings = home.settings.copy(
                    preferences = home.settings.preferences.copy(highContrast = strong),
                ),
            )
            // The Compose test harness cancels infinite transitions created while
            // autoAdvance is on. Take manual control before composing the guide.
            rule.runOnIdle { screen = home }
            rule.waitForIdle()
            rule.mainClock.autoAdvance = false
            rule.runOnIdle { screen = model }
            rule.mainClock.advanceTimeBy(224)
            rule.waitForIdle()
            val target = rule.onNodeWithTag("guideTarget", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            rule.onNodeWithTag("guideCard", useUnmergedTree = true).assertIsDisplayed()
            // Sample only the outline, excluding the icon, coach and surrounding content.
            fun edge(): IntArray = rule.runOnIdle {
                val margin = 10
                val shot = Bitmap.createBitmap(target.width.toInt() + 2*margin, target.height.toInt() + 2*margin, Bitmap.Config.ARGB_8888)
                val canvas = android.graphics.Canvas(shot)
                canvas.translate(margin - target.left, margin - target.top)
                root.draw(canvas)
                val pixels = IntArray(shot.width * shot.height)
                shot.getPixels(pixels, 0, shot.width, 0, 0, shot.width, shot.height)
                for (y in margin until shot.height - margin)
                    pixels.fill(0, y * shot.width + margin, (y + 1) * shot.width - margin)
                shot.recycle()
                pixels
            }
            try {
                rule.mainClock.advanceTimeBy(96)
                var before = edge()
                for (i in 1..8) {
                    rule.mainClock.advanceTimeBy(400)
                    val after = edge()
                    val changed = before.indices.count { before[it] != after[it] }
                    val row = listOf(strong, still, 400*i, changed).joinToString("\t")
                    if (still) assertEquals(row, 0, changed) else assertTrue(row, changed > 100)
                    before = after
                }
            } finally {
                rule.mainClock.autoAdvance = true
            }
        }
    }

}
