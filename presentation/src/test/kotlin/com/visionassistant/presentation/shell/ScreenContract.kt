package com.visionassistant.presentation.shell

import android.graphics.Bitmap
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.requiredSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.dp
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.ConversationState
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.ResultText
import com.visionassistant.application.api.SettingsState
import com.visionassistant.application.api.SmokeProgress
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.Tone
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.application.workspace.photo.PhotoId
import com.visionassistant.domain.currency.BanknoteNmsTally
import com.visionassistant.domain.currency.NoteCandidate
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.ConversationTurn
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.ThemeMode
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import com.visionassistant.domain.task.result.SignResult
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.RectNorm
import com.visionassistant.presentation.workspace.photo.LocalPhotoDecoder
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** No neural runtime and no device camera in this test. The fixtures live in the test classpath only. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "vi-rVN-w440dp-h980dp-mdpi", application = android.app.Application::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
abstract class ScreenContract {
    @get:Rule val rule = createComposeRule()
    // Different image identities exercise viewer replacement without reading any camera images.
    protected fun bitmap(id: String): Bitmap = Bitmap.createBitmap(240, 320, Bitmap.Config.ARGB_8888)
        .apply { eraseColor(android.graphics.Color.rgb(id.hashCode() and 255, 88, 118)) }

    // Test-only boxes. Exercise the same disagreement guard and Vietnamese formatter as the app.
    protected fun moneyState(partial: Boolean = false): Workspace {
        val tally = BanknoteNmsTally(requireAgreement = true, requiresVndInput = true, fusionAlpha = .4f)
        val evidence = tally.evaluate(listOf(100_000L, 100_000L, 50_000L).mapIndexed { i, value ->
            val label = if (partial && i == 2) 20_000L else value
            NoteCandidate(RectNorm(.1f, .01f+i*.32f, .9f, .28f+i*.32f), value, .97f,
                mapOf(label to .97f), freeEnergy = -3f)
        })
        assertEquals(if (partial) 200_000L else 250_000L, evidence.totalConfirmedVnd)
        return Workspace(FeatureMode.CURRENCY, feed = Feed.READY, photoId = photo(bitmap("money")),
            evidence = evidence, noticeTone = Tone.WARNING, output = ResultText.currency(evidence))
    }
    protected fun unknownSign(): Workspace {
        val result = TaskOutput(isFinal = true, signResult = SignResult.NoSignDetected)
        return Workspace(FeatureMode.TRAFFIC_SIGN, feed = Feed.READY, photoId = photo(bitmap("sign")),
            evidence = result.signResult, noticeTone = Tone.WARNING,
            output = ResultText.final(FeatureMode.TRAFFIC_SIGN, result))
    }
    protected val photos = java.util.IdentityHashMap<PhotoId, Bitmap>()
    protected fun decodeFixture(frame: PhotoId): Bitmap? =
        photos[frame]?.takeIf { frame.isValid }?.copy(Bitmap.Config.ARGB_8888, true)

    protected val still by lazy { bitmap("room") }
    protected val frame by lazy { photo(still) }
    protected fun photo(still: Bitmap): PhotoId {
        val w = still.width
        val h = still.height
        val pixels = IntArray(w * h)
        still.getPixels(pixels, 0, w, 0, 0, w, h)
        val pixelsFrame = FrameBuffer(w, h, ByteArray(pixels.size * 3) { (pixels[it / 3] shr (16 - it % 3 * 8)).toByte() }, 1, 1)
        return FrameBufferVault().replace(pixelsFrame).also { photos[it] = still }
    }
    protected val home = AssistantState(
        page = Page.HOME,
        settings = SettingsState(
            preferences = AppPreferences(themeMode = ThemeMode.LIGHT),
            access = DeviceAccess(Access.GRANTED, Access.GRANTED, true),
        ),
        setup = StartupState(
        progress = ProvisionProgress(ProvisionStatus.READY, 100),
        smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS })),
    )
    protected val chat by lazy {
        Workspace(
            FeatureMode.VQA,
            feed = Feed.READY,
            photoId = frame,
            conversation = ConversationState(
                transcript = listOf(
                    ConversationTurn(1, "Bên trái có gì?", "Một chiếc ghế sofa."),
                    ConversationTurn(2, "Ghế có màu gì?", "Ghế có màu be nhạt."),
                    ConversationTurn(3, "Trước ghế là gì?", "Phía trước ghế có một chiếc bàn gỗ."),
                ),
            ),
            output = "Phía trước ghế có một chiếc bàn gỗ.",
        )
    }
    protected lateinit var root: android.view.View
    protected var screen by mutableStateOf(home)
    protected var w by mutableStateOf(390)
    protected var h by mutableStateOf(844)
    protected var scale by mutableStateOf(1f)
    protected val events = mutableListOf<Action>()

    protected fun host(decode: (suspend (PhotoId) -> Bitmap?)? = null) {
        enableReaderService()
        rule.setContent {
            root = LocalView.current
            CompositionLocalProvider(LocalDensity provides Density(1f, scale),
                LocalPhotoDecoder provides (decode ?: { decodeFixture(it) })) {
                Box(Modifier.requiredSize(w.dp, h.dp).testTag("canvas")) {
                    AssistantApp(screen, events::add) { mod ->
                        Box(mod)
                    }
                }
            }
        }
    }

    protected fun render(id: String, model: AssistantState) {
        rule.runOnIdle { screen = model }
        rule.waitForIdle()
        if (model.session?.frozen == true && !model.waitingForVision) awaitPhoto()
        checkScreen(id)
    }

    protected fun awaitPhoto() {
        rule.waitUntil(5000) {
            rule.onAllNodesWithTag("rendered-photo", useUnmergedTree = true).fetchSemanticsNodes().size == 1
        }
        rule.waitForIdle()
    }

    protected fun checkScreen(id: String) {
        val bounds = rule.onNodeWithTag("canvas").assertIsDisplayed().fetchSemanticsNode().boundsInRoot
        assertEquals("$id width", w, bounds.width.toInt())
        assertEquals("$id height", h, bounds.height.toInt())
    }

    // Test fixtures only. Compose child order is not a recording of TalkBack traversal.
    private fun enableReaderService() {
        val manager = requireNotNull(org.robolectric.RuntimeEnvironment.getApplication()
            .getSystemService(android.view.accessibility.AccessibilityManager::class.java))
        val service = android.accessibilityservice.AccessibilityServiceInfo().apply {
            feedbackType = android.accessibilityservice.AccessibilityServiceInfo.FEEDBACK_SPOKEN
            eventTypes = android.view.accessibility.AccessibilityEvent.TYPES_ALL_MASK
        }
        org.robolectric.Shadows.shadowOf(manager).apply {
            setEnabledAccessibilityServiceList(listOf(service))
            setEnabled(true)
            setTouchExplorationEnabled(true)
        }
    }

    protected fun guided(s: Workspace? = null, index: Int = 0) = home.copy(
        page = if (s == null) Page.HOME else Page.FEATURE, session = s,
        walk = FirstUse.Walk(enabled = true, greeting = s == null, chapter = s?.mode, index = index)
    )

}
