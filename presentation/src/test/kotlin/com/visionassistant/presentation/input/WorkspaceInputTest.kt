package com.visionassistant.presentation.input

import android.content.Context
import android.media.AudioManager
import android.os.Build
import android.view.KeyEvent
import androidx.test.core.app.ApplicationProvider
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.AssistantState
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.api.Operation
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Prompt
import com.visionassistant.application.api.Sensor
import com.visionassistant.application.api.SettingsState
import com.visionassistant.application.api.SmokeProgress
import com.visionassistant.application.api.SpeechPurpose
import com.visionassistant.application.api.StartupState
import com.visionassistant.application.api.Voice
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.api.currentGuide
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.application.workspace.feedback.SpeechController
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.model.ProvisionStatus
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

/** Uses Android KeyEvent instances with explicit timestamps. No key is sent to the host OS. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = android.app.Application::class)
class WorkspaceInputTest {
    private val input = WorkspaceInput(300L, { 500L })
    private val camera = Workspace(FeatureMode.SCENE, Feed.READY, bindGeneration = 1)
    private val initial = AssistantState(
        page = Page.FEATURE,
        session = camera,
        settings = SettingsState(access = DeviceAccess(Access.GRANTED, Access.GRANTED)),
        setup = StartupState(
        progress = ProvisionProgress(ProvisionStatus.READY, 100),
        smoke = SmokeProgress(ModelRole.entries.associateWith { SmokeResult.PASS })),
    )
    private var view = initial
    private val commands = mutableListOf<Action>()
    private val lower = KeyEvent.KEYCODE_VOLUME_DOWN
    private val upper = KeyEvent.KEYCODE_VOLUME_UP
    private fun key(code: Int, down: Long, t: Long = down, up: Boolean = false, repeat: Int = 0,
                    flags: Int = 0, allowed: Boolean = true, device: Int = 1): Boolean {
        val event = KeyEvent(down, t, if (up) KeyEvent.ACTION_UP else KeyEvent.ACTION_DOWN,
            code, repeat, 0, device, 0, flags)
        return input.key(event, allowed, { view }, commands::add)
    }
    private fun release(code: Int, t: Long) = key(code, t, t + 70, up = true)
    private fun pair(code: Int, t: Long) {
        assertTrue(key(code, t))
        assertTrue(release(code, t))
    }

    @Test fun aVolumeShortcutCanNeverBypassTheHighlightedStepEvenOnRelease() {
        val intro = FirstUse.Walk(enabled = true, chapter = FeatureMode.SCENE)
        val walk = intro.copy(index = 0)
        view = initial.copy(walk = walk)
        assertTrue(key(lower, 100))
        view = initial.copy(walk = walk.copy(index = 1))
        assertTrue(release(lower, 100))
        assertTrue(commands.isEmpty())
        // A short press must stay attached to this step, including when the
        // same on-screen speaker also offers a full lesson on long press.
        val replay = Action.ReplayHint(requireNotNull(view.currentGuide).address)
        pair(upper, 1_250)
        assertEquals(listOf(replay), commands)
        assertTrue(key(upper, 1_900))
        view = initial.copy(walk = walk)
        assertTrue(release(upper, 1_900))
        assertEquals(listOf(replay), commands)
        pair(lower, 2_400)
        assertEquals(listOf(replay, Action.Capture), commands)
    }

    @Test fun holdingTheShutterAcrossLessonsRequiresAnotherPressEvenOnTheSameButton() {
        val walk = FirstUse.Walk(enabled = true, chapter = camera.mode)
        val last = requireNotNull(initial.copy(walk = walk).currentGuide).count - 1
        view = initial.copy(walk = walk.copy(index = last - 1))
        assertEquals(FirstUse.Target.CAPTURE, view.currentGuide?.tip?.target)
        assertTrue(key(lower, 100))
        view = initial.copy(walk = walk.copy(index = last))
        assertEquals(FirstUse.Target.CAPTURE, view.currentGuide?.tip?.target)
        assertTrue(release(lower, 100))
        assertTrue(commands.isEmpty())
        pair(lower, 700)
        assertEquals(listOf(Action.Capture), commands)
    }

    @Test fun releasingVolumeUpCannotStopANewReaderThatReplacedAnAnnouncement() {
        view = initial.copy(playback = initial.playback.copy(speaking = true, speechPurpose = SpeechPurpose.FEEDBACK))
        assertTrue(key(upper, 100))
        view = view.copy(playback = view.playback.copy(speechPurpose = SpeechPurpose.FEATURE))
        assertTrue(release(upper, 100))
        assertTrue(commands.isEmpty())
        pair(upper, 700)
        assertEquals(listOf(Action.ToggleSpeech), commands)
    }

    @Test fun trackingUpdatesDoNotBlockAnIntentionalStop() {
        val finder = Workspace(FeatureMode.OBJECT_FINDER, Feed.READY, operation = Operation.FINDING)
        view = initial.copy(session = finder, walk = FirstUse.Walk(enabled = true, chapter = finder.mode))
        val tracking = view.currentGuide?.address
        assertTrue(key(lower, 100))
        view = view.copy(session = finder.copy(search = finder.search.copy(trackingExpired = true)))
        assertTrue(tracking != view.currentGuide?.address)
        assertTrue(release(lower, 100))
        assertEquals(listOf(Action.StopFinding), commands)
    }

    @Test fun stopAfterALongPressIsImmediateAndAnEmptyFinderShortcutNeverStartsAFullLesson() {
        input.activate(Action.HearInstructions, 500, commands::add)
        input.activate(Action.ToggleSpeech, 575, commands::add)
        input.activate(Action.ToggleSpeech, 625, commands::add)
        assertEquals(listOf(Action.HearInstructions, Action.ToggleSpeech), commands)
        view = initial.copy(session = Workspace(FeatureMode.OBJECT_FINDER, Feed.READY))
        pair(lower, 1_200)
        assertEquals(listOf(Action.HearInstructions, Action.ToggleSpeech, Action.ToggleSpeech), commands)
    }

    @Test fun shortTapRequiresAMatchingReleaseAndRunsOnce() {
        assertTrue(key(lower, 100))
        assertTrue(commands.isEmpty())
        assertTrue(release(lower, 100))
        assertFalse(release(lower, 100))
        pair(upper, 230)
        assertEquals(listOf(Action.Capture, Action.ToggleSpeech), commands)
    }
    @Test fun repeatHoldChordAndCancelledKeyNeverOperateTheCamera() {
        assertTrue(key(lower, 100))
        assertFalse(key(lower, 100, 480, repeat = 1))
        assertFalse(key(lower, 100, 790, up = true))
        assertTrue(key(upper, 1000))
        assertFalse(key(upper, 1000, 1500, up = true))
        assertTrue(key(lower, 1800))
        assertFalse(key(upper, 1820))
        assertFalse(release(lower, 1800))
        assertFalse(release(upper, 1820))
        assertTrue(key(lower, 2400))
        assertFalse(key(lower, 2400, 2510, up = true, flags = KeyEvent.FLAG_CANCELED))
        assertTrue(key(upper, 3000))
        assertFalse(key(upper, 3000, 3090, up = true, device = 2))
        assertTrue(commands.isEmpty())
        pair(lower, 4000)
        assertEquals(listOf(Action.Capture), commands)
    }
    @Test fun noWindowFocusScreenReaderBackgroundDialogOrSettingsNeverOwnTheKeys() {
        val states = listOf(initial.copy(page = Page.SETTINGS), initial.copy(page = Page.PERMISSIONS),
            initial.copy(page = Page.HOME), initial.copy(page = Page.SETUP), initial.copy(setup = StartupState()),
            initial.copy(foreground = false), initial.copy(session = null),
            initial.copy(prompt = Prompt.ReplacePhoto), initial.copy(session = camera.copy(zoomed = true)),
            initial.copy(
                settings = initial.settings.copy(
                    preferences = AppPreferences(volumeShortcuts = false),
                ),
            ),
            initial.copy(
                settings = initial.settings.copy(
                    access = initial.settings.access.copy(touchExploration = true),
                ),
            ))
        for (candidate in states) {
            view = candidate
            for (code in listOf(lower, upper)) {
                assertFalse(key(code, 100))
                assertFalse(release(code, 100))
            }
        }
        view = initial
        assertFalse(key(lower, 0, allowed = false))
        assertFalse(key(KeyEvent.KEYCODE_HEADSETHOOK, 200))
        assertFalse(key(KeyEvent.KEYCODE_VOLUME_MUTE, 200))
        assertTrue(commands.isEmpty())
    }
    @Test fun noStaleReleaseAfterFocusLossPreviewChangeOrEndOfDictation() {
        assertTrue(key(lower, 0))
        input.reset()
        assertFalse(release(lower, 0))
        assertTrue(key(lower, 1000))
        view = initial.copy(session = camera.copy(bindGeneration = 2))
        assertTrue(release(lower, 1000))
        view = initial.copy(playback = initial.playback.copy(voice = Voice.LISTENING))
        assertTrue(key(lower, 2000))
        view = initial
        assertTrue(release(lower, 2000))
        assertTrue(key(upper, 3000))
        input.cancelPress()
        assertFalse(release(upper, 3000))
        assertTrue(commands.isEmpty())
    }
    @Test fun rapidRepeatedKeysNeverBecomeTheNewCommand() {
        pair(lower, 100)
        view = initial.copy(session = camera.copy(operation = Operation.INFERRING, operationId = 7))
        pair(lower, 240)
        pair(lower, 480)
        assertEquals(listOf(Action.Capture), commands)
        pair(lower, 950)
        assertEquals(Action.StopOperation(7), commands.last())
        view = initial.copy(playback = initial.playback.copy(voice = Voice.LISTENING))
        pair(lower, 1400)
        view = initial
        pair(lower, 1500)
        assertEquals(Action.FinishVoice, commands.last())
        assertEquals(3, commands.size)
    }

    @Test fun firstActivationIsImmediateButAnotherTapOnAReplacedControlIsNotANewIntent() {
        for ((first, next) in listOf(
            Action.Capture to Action.StopOperation(9),
            Action.Record to Action.FinishVoice,
            Action.Submit to Action.StopFinding,
            Action.CancelVoice to Action.Capture,
            Action.ToggleSpeech to Action.ToggleSpeech,
            Action.ToggleAutomatic to Action.ToggleAutomatic,
            Action.ToggleChat to Action.ToggleChat,
            Action.ToggleVolumeShortcuts to Action.ToggleVolumeShortcuts,
            Action.ToggleWifiOnly to Action.ToggleWifiOnly,
            Action.CheckModelUpdates to Action.CheckModelUpdates,
            Action.ApplyModelUpdates to Action.ApplyModelUpdates,
            Action.ChangeLight(1, true) to Action.ChangeLight(1, false),
            Action.Permission(Sensor.MIC) to Action.Permission(Sensor.MIC)
        )) {
            input.reset()
            commands.clear()
            input.activate(first, 100, commands::add)
            assertEquals(listOf(first), commands)
            input.activate(next, 190, commands::add)
            input.activate(next, 410, commands::add)
            assertEquals(listOf(first), commands)
            input.activate(next, 820, commands::add)
            assertEquals(listOf(first, next), commands)
        }
    }

    @Test fun editsResizeSliderAndDistinctControlsNeverShareAGlobalDelay() {
        val events = listOf(Action.Edit("c"), Action.Edit("cố"), Action.Edit("cốc"),
            Action.ResizePanel(.3f), Action.ResizePanel(.4f), Action.SetSize(2), Action.SetSize(3),
            Action.ToggleSpeech, Action.Capture, Action.Back)
        events.forEachIndexed { i, action -> input.activate(action, i.toLong(), commands::add) }
        assertEquals(events, commands)
    }

    @Test fun evenASystemOwnedFirstKeyProtectsAChordAndReleasingOneSideIsNotAPress() {
        view = initial.copy(session = camera.copy(operation = Operation.CAPTURING, operationId = 41))
        assertFalse(key(upper, 100))
        assertFalse(key(lower, 135))
        assertFalse(release(lower, 135))
        assertFalse(key(lower, 225))
        assertFalse(release(lower, 225))
        assertFalse(key(upper, 100, 390, up = true))
        assertTrue(commands.isEmpty())
        pair(lower, 800)
        assertEquals(listOf(Action.StopOperation(41)), commands)
    }

    @Test fun aPhysicalAndScreenPressOnTheSameSlotCannotCancelEachOtherAccidentally() {
        pair(lower, 100)
        input.activate(Action.StopOperation(77), 220, commands::add)
        assertEquals(listOf(Action.Capture), commands)
        commands.clear()
        input.activate(Action.Capture, 1100, commands::add)
        view = initial.copy(session = camera.copy(operation = Operation.INFERRING, operationId = 78))
        pair(lower, 1210)
        assertEquals(listOf(Action.Capture), commands)
        pair(lower, 1890)
        assertEquals(Action.StopOperation(78), commands.last())
    }

    @Test fun hold500msLetsRepeatActionDownAdjustVolumeWithoutShortcutAndTalkBackNeverSpeaksPiper() = runTest {
        // 1. TalkBack OFF + Volume Shortcuts ON: holding ~500ms passes repeat ACTION_DOWN (not swallowed) for 1-step volume.
        view = initial.copy(
            settings = initial.settings.copy(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false),
                preferences = AppPreferences(volumeShortcuts = true),
            ),
        )
        assertTrue(key(lower, down = 100, t = 100, repeat = 0))
        assertFalse(key(lower, down = 100, t = 600, repeat = 1, flags = KeyEvent.FLAG_LONG_PRESS))
        assertFalse(key(lower, down = 100, t = 660, up = true, repeat = 0))
        assertTrue("Holding ~500ms must not trigger shortcut action", commands.isEmpty())

        // 2. TalkBack ON yields volume keys and yields 100% of Piper playback (0% Piper speaking over TalkBack).
        var piperCalls = 0
        val speechEngine = object : SpeechEngine {
            override val hasMicrophone = true
            override val isTtsReady = true
            override val isSttReady = true
            override suspend fun speakClause(clauseVi: String, speedScale: Float, shouldContinue: () -> Boolean): Boolean {
                piperCalls++
                return true
            }
            override fun stopAudio() = Unit
            override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean) =
                SttResult(SttStatus.EMPTY_SPEECH)
        }
        val speechController = SpeechController(
            speechEngine = speechEngine,
            preferencesProvider = { AppPreferences(autoReadResult = true) },
            isTalkBackActiveProvider = { true },
        )
        speechController.speakSingle(this, "Kết quả cần đọc", manualReplay = true).join()
        assertEquals(0, piperCalls)
    }

    @Test fun repeatHoldAfterConsumedDownTriggersOneStepVolumeAdjustmentWithoutShortcut() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val audio = context.getSystemService(AudioManager::class.java)
        val steps = mutableListOf<Int>()
        val wiredInput = WorkspaceInput(300L, { 500L }) { direction ->
            steps += direction
            audio?.adjustSuggestedStreamVolume(
                direction,
                AudioManager.USE_DEFAULT_STREAM_TYPE,
                AudioManager.FLAG_SHOW_UI,
            )
            true
        }
        val state = initial.copy(
            settings = initial.settings.copy(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false),
                preferences = AppPreferences(volumeShortcuts = true),
            ),
        )
        val dispatched = mutableListOf<Action>()

        // 1. Hold VOLUME_DOWN ~500ms: repeat=0 consumed, repeat=1 triggers 1-step ADJUST_LOWER, UP balances DOWN/UP without Capture.
        assertTrue(wiredInput.key(KeyEvent(100, 100, KeyEvent.ACTION_DOWN, lower, 0), true, { state }, dispatched::add))
        assertTrue(steps.isEmpty())
        assertTrue(wiredInput.key(KeyEvent(100, 600, KeyEvent.ACTION_DOWN, lower, 1, 0, KeyEvent(100, 100, KeyEvent.ACTION_DOWN, lower, 0).deviceId, 0, KeyEvent.FLAG_LONG_PRESS), true, { state }, dispatched::add))
        assertEquals(listOf(AudioManager.ADJUST_LOWER), steps)
        assertTrue(wiredInput.key(KeyEvent(100, 660, KeyEvent.ACTION_UP, lower, 0), true, { state }, dispatched::add))
        assertTrue(dispatched.isEmpty())

        // 2. Hold VOLUME_UP ~500ms: repeat=0 consumed, repeat=1 triggers 1-step ADJUST_RAISE, UP balances DOWN/UP without ToggleSpeech.
        assertTrue(wiredInput.key(KeyEvent(1000, 1000, KeyEvent.ACTION_DOWN, upper, 0), true, { state }, dispatched::add))
        assertTrue(wiredInput.key(KeyEvent(1000, 1500, KeyEvent.ACTION_DOWN, upper, 1, 0, KeyEvent(1000, 1000, KeyEvent.ACTION_DOWN, upper, 0).deviceId, 0, KeyEvent.FLAG_LONG_PRESS), true, { state }, dispatched::add))
        assertEquals(listOf(AudioManager.ADJUST_LOWER, AudioManager.ADJUST_RAISE), steps)
        assertTrue(wiredInput.key(KeyEvent(1000, 1560, KeyEvent.ACTION_UP, upper, 0), true, { state }, dispatched::add))
        assertTrue(dispatched.isEmpty())

        // 3. Chord & TalkBack arbitration never trigger onHoldVolumeStep.
        assertTrue(wiredInput.key(KeyEvent(2000, 2000, KeyEvent.ACTION_DOWN, lower, 0), true, { state }, dispatched::add))
        assertFalse(wiredInput.key(KeyEvent(2020, 2020, KeyEvent.ACTION_DOWN, upper, 0), true, { state }, dispatched::add))
        assertFalse(wiredInput.key(KeyEvent(2000, 2500, KeyEvent.ACTION_DOWN, lower, 1), true, { state }, dispatched::add))
        assertEquals(2, steps.size)
        assertFalse(wiredInput.key(KeyEvent(2000, 2550, KeyEvent.ACTION_UP, lower, 0), true, { state }, dispatched::add))
        assertFalse(wiredInput.key(KeyEvent(2020, 2550, KeyEvent.ACTION_UP, upper, 0), true, { state }, dispatched::add))

        val talkBackState = state.copy(
            settings = state.settings.copy(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = true),
            ),
        )
        assertFalse(wiredInput.key(KeyEvent(3000, 3000, KeyEvent.ACTION_DOWN, lower, 0), false, { talkBackState }, dispatched::add))
        assertFalse(wiredInput.key(KeyEvent(3000, 3500, KeyEvent.ACTION_DOWN, lower, 1), false, { talkBackState }, dispatched::add))
        assertEquals(2, steps.size)
        assertTrue(dispatched.isEmpty())
    }

    @Test fun holdVolumeAdjustBalancesDownAndUpAcrossRepeatsAndClearsOnChord() {
        val steps = mutableListOf<Int>()
        val wiredInput = WorkspaceInput(300L, { 500L }) { direction ->
            steps += direction
            true
        }
        val state = initial.copy(
            settings = initial.settings.copy(
                access = DeviceAccess(Access.GRANTED, Access.GRANTED, touchExploration = false),
                preferences = AppPreferences(volumeShortcuts = true),
            ),
        )
        val dispatched = mutableListOf<Action>()

        // Multi-repeat hold: initial DOWN, repeat=1, repeat=2, and matching UP all return true cleanly.
        assertTrue(wiredInput.key(KeyEvent(100, 100, KeyEvent.ACTION_DOWN, lower, 0), true, { state }, dispatched::add))
        assertTrue(wiredInput.key(KeyEvent(100, 600, KeyEvent.ACTION_DOWN, lower, 1), true, { state }, dispatched::add))
        assertTrue(wiredInput.key(KeyEvent(100, 650, KeyEvent.ACTION_DOWN, lower, 2), true, { state }, dispatched::add))
        assertTrue(wiredInput.key(KeyEvent(100, 700, KeyEvent.ACTION_UP, lower, 0), true, { state }, dispatched::add))
        assertEquals(listOf(AudioManager.ADJUST_LOWER, AudioManager.ADJUST_LOWER), steps)
        assertTrue(dispatched.isEmpty())

        // Stale subsequent UP is NOT treated as adjusting.
        assertFalse(wiredInput.key(KeyEvent(100, 750, KeyEvent.ACTION_UP, lower, 0), true, { state }, dispatched::add))

        // If chord starts mid-adjusting hold, UP yields false cleanly.
        assertTrue(wiredInput.key(KeyEvent(1000, 1000, KeyEvent.ACTION_DOWN, lower, 0), true, { state }, dispatched::add))
        assertTrue(wiredInput.key(KeyEvent(1000, 1500, KeyEvent.ACTION_DOWN, lower, 1), true, { state }, dispatched::add))
        assertFalse(wiredInput.key(KeyEvent(1510, 1510, KeyEvent.ACTION_DOWN, upper, 0), true, { state }, dispatched::add))
        assertFalse(wiredInput.key(KeyEvent(1000, 1560, KeyEvent.ACTION_UP, lower, 0), true, { state }, dispatched::add))
        assertFalse(wiredInput.key(KeyEvent(1510, 1560, KeyEvent.ACTION_UP, upper, 0), true, { state }, dispatched::add))
        assertTrue(dispatched.isEmpty())
    }

    @Test fun deep2_preferredVolumeAdjustStreamSelectsAccessibilityStreamWhenPresentAndFallsBackPreO() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val audio = context.getSystemService(AudioManager::class.java)!!
        val shadow = Shadows.shadowOf(audio)
        shadow.setStreamMaxVolume(15)

        assertEquals(
            AudioManager.STREAM_ACCESSIBILITY,
            preferredVolumeAdjustStream(audio, accessibilityActive = true, sdkInt = Build.VERSION_CODES.O),
        )
        assertEquals(
            AudioManager.STREAM_MUSIC,
            preferredVolumeAdjustStream(audio, accessibilityActive = false, sdkInt = Build.VERSION_CODES.O),
        )
        assertEquals(
            AudioManager.STREAM_MUSIC,
            preferredVolumeAdjustStream(audio, accessibilityActive = true, sdkInt = Build.VERSION_CODES.N_MR1),
        )
        shadow.setStreamMaxVolume(0)
        assertEquals(
            AudioManager.STREAM_MUSIC,
            preferredVolumeAdjustStream(audio, accessibilityActive = true, sdkInt = Build.VERSION_CODES.UPSIDE_DOWN_CAKE),
        )
    }
}
