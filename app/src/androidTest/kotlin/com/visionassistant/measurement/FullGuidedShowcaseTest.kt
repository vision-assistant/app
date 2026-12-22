package com.visionassistant.measurement

import android.app.Activity
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.activity.enableEdgeToEdge
import androidx.compose.foundation.Image
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.core.view.WindowCompat
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.visionassistant.VisionAssistantApplication
import com.visionassistant.WithPhotoDecoder
import com.visionassistant.application.api.*
import com.visionassistant.application.bootstrap.AssistantController
import com.visionassistant.application.bootstrap.Definitions
import com.visionassistant.application.bootstrap.FeatureServices
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.application.port.delivery.ModelProvisioner
import com.visionassistant.application.port.storage.PreferencesStore
import com.visionassistant.domain.finder.RotationSample
import com.visionassistant.domain.speech.HapticAudioPolicy
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.ThemeMode
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.PostureSnapshot
import com.visionassistant.domain.vision.VisionGatePolicy
import com.visionassistant.infrastructure.android.DataGraph
import com.visionassistant.presentation.design.useDarkTheme
import com.visionassistant.presentation.input.WorkspaceInput
import com.visionassistant.presentation.shell.AssistantApp
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Single-session continuous live S25 video showcase:
 * 1. Zero Activity restarts — stays inside ONE open AssistantApp session from start to finish.
 * 2. Complete Guided Onboarding from Welcome card #1 through all 6 features + 13 Settings & Permissions steps.
 * 3. Visible Android soft keyboard (IME) pop-up and progressive typing for VQA & Object Finder (zero mic demo).
 * 4. Sub-millisecond digital PCM audio capture (22,050 Hz Piper V4 TTS + 16,000 Hz Earcons) stamped with SystemClock.elapsedRealtimeNanos().
 */
@RunWith(AndroidJUnit4::class)
class FullGuidedShowcaseTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = runner.targetContext.applicationContext as VisionAssistantApplication
    private lateinit var data: DataGraph
    private lateinit var ctl: AssistantController
    private lateinit var hostActivity: ComponentActivity

    private fun emitStatus(line: String) {
        runner.sendStatus(2, Bundle().apply { putString("stream", "\nVA_DEMO\t$line\n") })
    }

    private class InMemoryOnboardingPrefs(initial: AppPreferences) : PreferencesStore {
        private val state = MutableStateFlow(initial)
        override val preferencesFlow: Flow<AppPreferences> = state.asStateFlow()
        override suspend fun updateTheme(mode: ThemeMode) { state.update { it.copy(themeMode = mode) } }
        override suspend fun updateFontScaleStep(step: Int) { state.update { it.copy(fontScaleStep = AppPreferences.fontStep(step)) } }
        override suspend fun updateHighContrast(enabled: Boolean) { state.update { it.copy(highContrast = enabled) } }
        override suspend fun updateSpeechSpeed(scale: Float) { state.update { it.copy(speechSpeedScale = AppPreferences.speechStop(scale)) } }
        override suspend fun updateAutoRead(enabled: Boolean) { state.update { it.copy(autoReadResult = enabled) } }
        override suspend fun updateGuides(enabled: Boolean) { state.update { it.copy(showGuides = enabled) } }
        override suspend fun completeIntro() { state.update { it.copy(hasSeenIntro = true) } }
        override suspend fun rememberGuidedMode(name: String) { state.update { it.copy(guidedModes = it.guidedModes + name) } }
        override suspend fun updateHaptics(enabled: Boolean) { state.update { it.copy(hapticFeedback = enabled) } }
        override suspend fun updateVolumeShortcuts(enabled: Boolean) { state.update { it.copy(volumeShortcuts = enabled) } }
        override suspend fun updateWifiOnlyDownload(wifiOnly: Boolean) { state.update { it.copy(wifiOnlyModelDownload = wifiOnly) } }
    }

    private class AudioTimelineRecorder(private val outDir: File) {
        private val seq = AtomicInteger(0)
        private val events = JSONArray()
        private val lock = Any()
        private val policy = HapticAudioPolicy()

        init {
            outDir.mkdirs()
            outDir.listFiles()?.forEach { it.delete() }
        }

        fun recordPcm(kind: String, sampleRateHz: Int, pcm: ShortArray, startNs: Long, endNs: Long) {
            if (pcm.isEmpty()) return
            val id = seq.incrementAndGet()
            val fileName = "evt_%04d_%s_%d.pcm".format(id, kind, sampleRateHz)
            val bytes = ByteArray(pcm.size * 2)
            ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm)
            FileOutputStream(File(outDir, fileName)).use { it.write(bytes) }
            synchronized(lock) {
                events.put(
                    JSONObject()
                        .put("id", id)
                        .put("kind", kind)
                        .put("sr", sampleRateHz)
                        .put("samples", pcm.size)
                        .put("start_ns", startNs)
                        .put("end_ns", endNs)
                        .put("file", fileName)
                )
            }
        }

        fun synthesizeEarcon(signal: HapticSignal): ShortArray? {
            val segments = policy.pattern(signal).tones
            if (segments.isEmpty()) return null
            val sr = policy.earconSampleRateHz
            fun samples(ms: Int) = (ms * sr) / 1_000
            val out = ShortArray(segments.sumOf { samples(it.durationMs).coerceAtLeast(1) + samples(it.gapAfterMs) })
            var cursor = 0
            for (seg in segments) {
                val n = samples(seg.durationMs).coerceAtLeast(1)
                val fadeSamples = (n / policy.earconFadeMinDivisor.coerceAtLeast(1)).coerceAtLeast(1)
                val omega = 2.0 * PI * seg.freqHz / sr.toDouble()
                for (i in 0 until n) {
                    val env = when {
                        i < fadeSamples -> 0.5 * (1.0 - cos(PI * i / fadeSamples.toDouble()))
                        i >= n - fadeSamples -> 0.5 * (1.0 - cos(PI * (n - 1 - i) / fadeSamples.toDouble()))
                        else -> 1.0
                    }
                    val sample = sin(omega * i) * seg.amplitude * env * Short.MAX_VALUE
                    out[cursor++] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                cursor += samples(seg.gapAfterMs)
            }
            return out
        }

        fun saveManifest(sessionStartNs: Long, sessionEndNs: Long) {
            val root = JSONObject()
                .put("session_start_ns", sessionStartNs)
                .put("session_end_ns", sessionEndNs)
                .put("events", synchronized(lock) { JSONArray(events.toString()) })
            File(outDir, "audio_ledger.json").writeText(root.toString(2))
        }
    }

    private class TappedSpeechEngine(
        private val delegate: SpeechEngine,
        private val recorder: AudioTimelineRecorder,
    ) : SpeechEngine by delegate {
        override suspend fun playPreparedPcm(
            pcmSamples: ShortArray,
            speedScale: Float,
            shouldContinue: () -> Boolean,
        ): Boolean {
            if (pcmSamples.isEmpty() || !shouldContinue()) return false
            val copy = pcmSamples.copyOf()
            val startNs = SystemClock.elapsedRealtimeNanos()
            val ok = delegate.playPreparedPcm(pcmSamples, speedScale, shouldContinue)
            val endNs = SystemClock.elapsedRealtimeNanos()
            val playedSamples = if (ok) {
                copy.size
            } else {
                val maxPlayed = (((endNs - startNs).coerceAtLeast(0L) * 22_050L) / 1_000_000_000L).toInt()
                maxPlayed.coerceIn(0, copy.size)
            }
            if (playedSamples > 220) {
                recorder.recordPcm("tts", 22_050, copy.copyOf(playedSamples), startNs, endNs)
            }
            return ok
        }

        override suspend fun speakClause(
            clauseVi: String,
            speedScale: Float,
            shouldContinue: () -> Boolean,
        ): Boolean {
            val pcm = delegate.synthesizeClausePcm(clauseVi, speedScale, shouldContinue) ?: return false
            return try {
                playPreparedPcm(pcm, 1f, shouldContinue)
            } finally {
                pcm.fill(0)
            }
        }
    }

    private class TappedHaptics(
        private val delegate: HapticFeedback,
        private val recorder: AudioTimelineRecorder,
    ) : HapticFeedback {
        override fun emit(signal: HapticSignal, enabled: Boolean) {
            if (enabled) {
                val startNs = SystemClock.elapsedRealtimeNanos()
                recorder.synthesizeEarcon(signal)?.let { pcm ->
                    val durNs = (pcm.size * 1_000_000_000L) / 16_000L
                    recorder.recordPcm("earcon_${signal.name.lowercase()}", 16_000, pcm, startNs, startNs + durNs)
                }
            }
            delegate.emit(signal, enabled)
        }

        override suspend fun awaitAudioIdle(maxWaitMs: Long) = delegate.awaitAudioIdle(maxWaitMs)
    }

    private class SwitchableLiveStream(
        delegate: FrameSource,
        private val poolDir: File,
        private val manifest: JSONObject,
    ) : FrameSource by delegate, AutoCloseable {
        private val w = 640
        private val h = 480
        private val frameBytes = w * h * 3L
        @Volatile private var currentKey = "scene_hanoi_sidewalk"
        @Volatile private var isPanStream = false
        @Volatile private var hashes: List<String> = loadHashes("scene_hanoi_sidewalk")
        @Volatile private var previewIndex = 0
        private var currentRgb = readRgb(hashes.first())
        private var seq = 0L

        override val hasRearCamera = true
        override val torchState = MutableStateFlow(CameraLight.OFF)
        override val dimPreview = emptyFlow<Boolean>()
        override suspend fun setTorch(enabled: Boolean): Boolean {
            torchState.value = if (enabled) CameraLight.ON else CameraLight.OFF
            return true
        }
        override fun turnOffTorch() { torchState.value = CameraLight.OFF }
        override fun release() = Unit
        override fun finderRotation() = emptyFlow<RotationSample>()
        override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)

        private fun loadHashes(key: String): List<String> {
            val arr = manifest.getJSONArray(key)
            return List(arr.length()) { arr.getString(it) }
        }

        private fun readRgb(sha: String): ByteArray {
            val f = File(poolDir, "$sha.rgb")
            check(f.isFile && f.length() == frameBytes) { "Missing RGB $sha in $poolDir" }
            return f.readBytes()
        }

        private fun toBitmap(rgb: ByteArray): Bitmap =
            Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bmp ->
                val row = IntArray(w)
                var c = 0
                for (y in 0 until h) {
                    for (x in 0 until w) {
                        val r = rgb[c++].toInt() and 255
                        val g = rgb[c++].toInt() and 255
                        val b = rgb[c++].toInt() and 255
                        row[x] = (255 shl 24) or (r shl 16) or (g shl 8) or b
                    }
                    bmp.setPixels(row, 0, w, 0, y, w, 1)
                }
            }

        private val _preview = MutableStateFlow(toBitmap(currentRgb))
        val preview: StateFlow<Bitmap> = _preview.asStateFlow()

        @Synchronized
        fun switchScene(key: String, pan: Boolean = false) {
            currentKey = key
            isPanStream = pan
            hashes = loadHashes(key)
            previewIndex = 0
            currentRgb = readRgb(hashes[0])
            _preview.value = toBitmap(currentRgb)
        }

        @Synchronized
        private fun setFrameAt(index: Int) {
            val list = hashes
            if (list.isEmpty()) return
            val safe = index.coerceIn(0, list.lastIndex)
            previewIndex = safe
            currentRgb = readRgb(list[safe])
            _preview.value = toBitmap(currentRgb)
        }

        suspend fun runContinuousPreview() {
            while (currentCoroutineContext().isActive) {
                val list = hashes
                if (list.size <= 1) {
                    delay(120L)
                    continue
                }
                if (isPanStream) {
                    val nextIdx = (previewIndex + 1) % list.size
                    withContext(Dispatchers.IO) { setFrameAt(nextIdx) }
                    delay(130L)
                } else {
                    if (previewIndex < list.lastIndex) {
                        withContext(Dispatchers.IO) { setFrameAt(previewIndex + 1) }
                        delay(75L)
                    } else {
                        val osc = if (list.size >= 3) list.lastIndex - 1 else 0
                        withContext(Dispatchers.IO) { setFrameAt(osc) }
                        delay(150L)
                        withContext(Dispatchers.IO) { setFrameAt(list.lastIndex) }
                        delay(150L)
                    }
                }
            }
        }

        @Synchronized
        private fun supplyCaptureFrame(): FrameBuffer {
            val list = hashes
            val idx = if (isPanStream) previewIndex.coerceIn(0, list.lastIndex) else list.lastIndex
            val rgb = readRgb(list[idx])
            currentRgb = rgb
            _preview.value = toBitmap(rgb)
            return FrameBuffer(w, h, rgb.copyOf(), SystemClock.elapsedRealtime(), ++seq)
        }

        override suspend fun captureBestFrame(policy: VisionGatePolicy) =
            withContext(Dispatchers.IO) { supplyCaptureFrame() }

        override suspend fun captureWithGate(policy: VisionGatePolicy, strictGlare: Boolean) =
            captureBestFrame(policy)

        override fun openFrameStream(targetHz: Float) =
            openPacedStream { (1000f / targetHz).toLong() }

        override fun openPacedStream(intervalMs: () -> Long) = flow {
            while (currentCoroutineContext().isActive) {
                val frame = withContext(Dispatchers.IO) { supplyCaptureFrame() }
                try {
                    emit(frame)
                } finally {
                    frame.closeZeroFill()
                }
                delay(intervalMs().coerceAtLeast(1L))
            }
        }

        @Synchronized
        override fun close() {
            currentRgb.fill(0)
        }
    }

    /** Waits for speech to start (up to startWaitMs) and then completely finish speaking, plus natural human reading pause. */
    private fun waitSpeechAndPause(startWaitMs: Long = 1_400L, extraReadPauseMs: Long = 900L, maxSpeakMs: Long = 28_000L) {
        val t0 = SystemClock.elapsedRealtime()
        var sawSpeaking = ctl.state.value.playback.speaking
        while (!sawSpeaking && SystemClock.elapsedRealtime() - t0 < startWaitMs) {
            rule.waitForIdle()
            SystemClock.sleep(45)
            sawSpeaking = ctl.state.value.playback.speaking
        }
        val tSpeak = SystemClock.elapsedRealtime()
        while (ctl.state.value.playback.speaking && SystemClock.elapsedRealtime() - tSpeak < maxSpeakMs) {
            rule.waitForIdle()
            SystemClock.sleep(50)
        }
        rule.waitForIdle()
        if (extraReadPauseMs > 0) {
            val tPause = SystemClock.elapsedRealtime()
            while (SystemClock.elapsedRealtime() - tPause < extraReadPauseMs) {
                rule.waitForIdle()
                SystemClock.sleep(50)
            }
        }
    }

    private fun clickGuideNext(pauseBeforeMs: Long = 650L) {
        val initialAddress = ctl.state.value.currentGuide?.address ?: return
        waitSpeechAndPause(startWaitMs = 1_300L, extraReadPauseMs = pauseBeforeMs)
        val guide = ctl.state.value.currentGuide ?: return
        // If GuidePlayback auto-advanced during speech completion (e.g. Home overview tour), do not double-advance!
        if (guide.address != initialAddress) return
        if (!guide.canAdvance) return
        try {
            rule.onNodeWithTag("guideNext", useUnmergedTree = true).performClick()
        } catch (_: Throwable) {
            ctl.send(guide.advance())
        }
        rule.waitForIdle()
        // If guideCard was temporarily obscured or clipped in scroll view, guarantee progression cleanly
        if (ctl.state.value.currentGuide?.address == initialAddress) {
            ctl.send(guide.advance())
            rule.waitForIdle()
        }
    }

    /** Focuses the Compose text field so the real Android soft keyboard (IME) slides up on screen, types progressively, then hides IME cleanly. */
    private fun focusShowKeyboardAndType(fieldDescription: String, fullText: String) {
        val field = rule.onNodeWithContentDescription(fieldDescription)
        field.performClick()
        rule.waitForIdle()
        runner.runOnMainSync {
            val imm = hostActivity.getSystemService(Activity.INPUT_METHOD_SERVICE) as? InputMethodManager
            hostActivity.currentFocus?.let { view ->
                imm?.showSoftInput(view, 0)
            }
        }
        // Let the viewer clearly see the on-screen keyboard slide up
        SystemClock.sleep(750)
        rule.waitForIdle()

        // Progressive human typing chunks while soft keyboard is visibly up on screen!
        val words = fullText.split(" ")
        var partial = ""
        for ((i, w) in words.withIndex()) {
            partial = if (i == 0) w else "$partial $w"
            ctl.send(Action.Edit(partial))
            rule.waitForIdle()
            SystemClock.sleep(230)
        }
        // Hold typed text with keyboard visible so viewer can read both keyboard + Vietnamese text
        SystemClock.sleep(850)
        runner.runOnMainSync {
            val imm = hostActivity.getSystemService(Activity.INPUT_METHOD_SERVICE) as? InputMethodManager
            imm?.hideSoftInputFromWindow(hostActivity.window.decorView.windowToken, 0)
        }
        SystemClock.sleep(550)
        rule.waitForIdle()
    }

    private fun tapFeatureTile(titleVi: String) {
        rule.onNodeWithText(titleVi).assertIsEnabled().performClick()
        rule.waitUntil(timeoutMillis = 25_000) {
            ctl.state.value.page == Page.FEATURE && ctl.state.value.session?.feed == Feed.READY
        }
        rule.waitForIdle()
    }

    private fun tapCaptureAndAwaitResult(isVqaAnchor: Boolean = false) {
        rule.onNodeWithContentDescription("Chụp").assertIsEnabled().performClick()
        if (isVqaAnchor) {
            rule.waitUntil(timeoutMillis = 30_000) {
                val s = ctl.state.value.session
                s != null && !s.busy && s.chatVisible
            }
        } else {
            rule.waitUntil(timeoutMillis = 45_000) {
                val s = ctl.state.value.session
                s != null && !s.busy && (s.resultPhotoVisible || s.notice.isNotBlank())
            }
        }
        rule.waitForIdle()
    }

    private fun leaveFeatureToHome() {
        rule.onNodeWithContentDescription("Quay lại").performClick()
        rule.waitForIdle()
        SystemClock.sleep(350)
        if (ctl.state.value.prompt != null) {
            // Wait for confirmation dialog prompt speech, then confirm "Rời đi"
            waitSpeechAndPause(startWaitMs = 900L, extraReadPauseMs = 650L)
            val id = ctl.state.value.promptId
            try {
                rule.onNodeWithText("Rời đi").performClick()
            } catch (_: Throwable) {
                ctl.send(Action.Confirm(id))
            }
        }
        rule.waitUntil(timeoutMillis = 15_000) { ctl.state.value.page == Page.HOME }
        rule.waitForIdle()
    }

    @Test
    fun recordFullOnboardingAndFeatureShowcase() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Explicit live S25 video recording run", args.getString("vaFullDemo") == "true")
        check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        check(Build.SUPPORTED_ABIS.any { it == "arm64-v8a" })

        data = app.services
        runBlocking {
            check(data.modelProvisioner.areAllRequiredBundlesVerified()) { "All 6 Tier-1 bundles must be verified" }
        }

        val poolDir = File("/data/local/tmp/va_stream_pool")
        val manifest = JSONObject(File(poolDir, "demo_streams.json").readText())
        val audioDir = File(app.cacheDir, "demo_audio_ledger")
        val audioRecorder = AudioTimelineRecorder(audioDir)
        val tappedSpeech = TappedSpeechEngine(data.speechEngine, audioRecorder)
        val tappedHaptics = TappedHaptics(data.haptics, audioRecorder)
        val prefs = InMemoryOnboardingPrefs(
            AppPreferences(
                themeMode = ThemeMode.LIGHT,
                hasSeenIntro = false,
                showGuides = true,
                autoReadResult = true,
                hapticFeedback = true,
                guidedModes = emptySet(),
            )
        )
        val installedOnly = object : ModelProvisioner by data.modelProvisioner {
            override fun ensureAllBundlesReady(wifiOnly: Boolean): Flow<ProvisionProgress> = error("Pre-installed")
            override fun ensurePortableVlm(wifiOnly: Boolean): Flow<ProvisionProgress> = error("Pre-installed")
        }

        val sessionStartNs = SystemClock.elapsedRealtimeNanos()
        emitStatus("SESSION_START_NS\t$sessionStartNs")

        SwitchableLiveStream(data.frameSource, poolDir, manifest).use { camera ->
            ActivityScenario.launch(ComponentActivity::class.java).use { scenario ->
                scenario.onActivity { host ->
                    hostActivity = host
                    host.enableEdgeToEdge()
                    host.window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
                    ctl = AssistantController(host.lifecycleScope, prefs, installedOnly, data.modelSmoke) {
                        withContext(Dispatchers.IO) {
                            val finderClasses = data.modelStore.getDescriptor(ModelRole.OBJECT_DETECTOR).perClassThresholds.size
                            FeatureServices(
                                camera,
                                data.vlmEngine,
                                data.specialistEngine,
                                tappedSpeech,
                                data.modelStore,
                                tappedHaptics,
                                Definitions(
                                    data.loadPromptCatalog(),
                                    data.loadObjectLexicon(finderClasses),
                                    data.loadTrafficSigns(),
                                ),
                                { data.isThermalThrottling },
                                SystemClock::elapsedRealtime,
                                Dispatchers.Default,
                                lowMemory = { data.isLowMemory },
                                setupCueSpeaker = data.setupCueSpeaker,
                                thermalSevere = { data.isThermalSevere },
                            )
                        }
                    }
                    ctl.foreground(DeviceAccess(Access.GRANTED, Access.GRANTED))
                    val clicks = WorkspaceInput()
                    host.setContent {
                        val state by ctl.state.collectAsStateWithLifecycle()
                        val dark = useDarkTheme(state)
                        SideEffect {
                            WindowCompat.getInsetsController(host.window, host.window.decorView).apply {
                                isAppearanceLightStatusBars = !dark
                                isAppearanceLightNavigationBars = !dark
                            }
                        }
                        WithPhotoDecoder(ctl.photos) {
                            AssistantApp(state, { action ->
                                clicks.activate(action, SystemClock.uptimeMillis(), ctl::send)
                            }) { modifier ->
                                val binding = state.session?.bindGeneration
                                val bmp by camera.preview.collectAsStateWithLifecycle()
                                Image(bmp.asImageBitmap(), null, modifier, contentScale = ContentScale.Crop)
                                LaunchedEffect(binding) {
                                    if (binding != null) {
                                        launch { camera.runContinuousPreview() }
                                        delay(450L)
                                        ctl.send(Action.CameraState(binding, Feed.READY))
                                    }
                                }
                            }
                        }
                    }
                }

                // Wait for HomeScreen + 6/6 SilentSmoke ready
                rule.waitUntil(timeoutMillis = 90_000) {
                    ctl.state.value.let { it.page == Page.HOME && it.setup.ready && it.currentGuide != null }
                }
                check(ctl.state.value.setup.smoke?.accepted == true)
                emitStatus("PHASE_1_HOME_WELCOME_START\t${SystemClock.elapsedRealtimeNanos()}")

                // =========================================================================
                // PART 1: HOME OVERVIEW CARDS (Welcome greeting + ALL 6 color-tile orientation cards)
                // Let GuidePlayback's natural Piper V4 speech finish on EVERY SINGLE card (0..6)
                // so none of the 7 welcome/overview cards is ever skipped!
                // =========================================================================
                var lastOverviewId = ""
                val overviewDeadline = SystemClock.elapsedRealtime() + 90_000L
                while (ctl.state.value.currentGuide?.overview != null && SystemClock.elapsedRealtime() < overviewDeadline) {
                    val g = ctl.state.value.currentGuide ?: break
                    if (g.tip.id != lastOverviewId) {
                        lastOverviewId = g.tip.id
                        emitStatus("WELCOME_OVERVIEW_${g.overview}\t${g.tip.id}")
                    }
                    // Wait while this overview card speaks; if auto-advance didn't move after 1.6s idle, click Next once
                    val addr = g.address
                    waitSpeechAndPause(startWaitMs = 1_400L, extraReadPauseMs = 1_100L)
                    val cur = ctl.state.value.currentGuide
                    if (cur != null && cur.overview != null && cur.address == addr && !ctl.state.value.playback.speaking) {
                        try {
                            rule.onNodeWithTag("guideNext", useUnmergedTree = true).performClick()
                        } catch (_: Throwable) {
                            ctl.send(cur.advance())
                        }
                        rule.waitForIdle()
                    }
                }

                // =========================================================================
                // PART 2: GUIDED HANDS-ON ONBOARDING ACROSS ALL 6 FEATURES + SETTINGS
                // =========================================================================

                // --- 2.1 Guided Feature 1: MÔ TẢ CẢNH (F1 Scene — 49 Hàng Đào Hanoi Sidewalk) ---
                check(ctl.state.value.currentGuide?.open == FeatureMode.SCENE)
                waitSpeechAndPause(startWaitMs = 1_300L, extraReadPauseMs = 800L)
                camera.switchScene("scene_hanoi_sidewalk", pan = false)
                emitStatus("GUIDED_F1_SCENE_OPEN")
                tapFeatureTile("Mô tả cảnh")
                while (ctl.state.value.currentGuide?.canNext == true) {
                    val tipId = ctl.state.value.currentGuide?.tip?.id.orEmpty()
                    emitStatus("GUIDED_F1_CAMERA_TIP\t$tipId")
                    if (ctl.state.value.currentGuide?.tip?.signal != null) {
                        waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 350L)
                        ctl.state.value.currentGuide?.address?.let { ctl.send(Action.PlayHintSignal(it)) }
                        SystemClock.sleep(650)
                    }
                    clickGuideNext(pauseBeforeMs = 700L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 700L)
                tapCaptureAndAwaitResult(isVqaAnchor = false)
                emitStatus("GUIDED_F1_RESULT\t${ctl.state.value.session?.output?.take(80)}")
                // Let Piper V4 finish reading the full Hanoi sidewalk scene description + result guide tips
                waitSpeechAndPause(startWaitMs = 2_000L, extraReadPauseMs = 1_100L)
                while (ctl.state.value.currentGuide?.canNext == true) {
                    val tipId = ctl.state.value.currentGuide?.tip?.id.orEmpty()
                    emitStatus("GUIDED_F1_RESULT_TIP\t$tipId")
                    if (ctl.state.value.currentGuide?.tip?.signal != null) {
                        waitSpeechAndPause(startWaitMs = 1_100L, extraReadPauseMs = 300L)
                        ctl.state.value.currentGuide?.address?.let { ctl.send(Action.PlayHintSignal(it)) }
                        SystemClock.sleep(650)
                    }
                    clickGuideNext(pauseBeforeMs = 650L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 700L)
                leaveFeatureToHome()

                // --- 2.2 Guided Feature 2: HỎI VỀ ẢNH (F2 VQA — Nước Mía Siêu Sạch + Keyboard Typing!) ---
                check(ctl.state.value.currentGuide?.open == FeatureMode.VQA)
                waitSpeechAndPause(startWaitMs = 1_300L, extraReadPauseMs = 800L)
                camera.switchScene("vqa_sidewalk_menu", pan = false)
                emitStatus("GUIDED_F2_VQA_OPEN")
                tapFeatureTile("Hỏi về ảnh")
                while (ctl.state.value.currentGuide?.canNext == true) {
                    clickGuideNext(pauseBeforeMs = 700L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 700L)
                tapCaptureAndAwaitResult(isVqaAnchor = true)
                // Advance through asking tips to askField ("Gõ câu hỏi")
                while (ctl.state.value.currentGuide?.canNext == true) {
                    clickGuideNext(pauseBeforeMs = 650L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 650L)
                // Pop up real on-screen keyboard and type Turn 1 question!
                focusShowKeyboardAndType("Câu hỏi về ảnh", "Quầy nước bán những món gì?")
                // Wait for draft guide ("Gửi câu hỏi") speech
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 750L)
                rule.onNodeWithText("Gửi").performClick()
                rule.waitUntil(timeoutMillis = 45_000) {
                    val s = ctl.state.value.session
                    s != null && !s.busy && s.conversation.transcript.size >= 1 &&
                        s.conversation.transcript.last().assistantAnswer.isNotBlank()
                }
                emitStatus("GUIDED_F2_TURN1_ANS\t${ctl.state.value.session?.conversation?.transcript?.lastOrNull()?.assistantAnswer?.take(80)}")
                waitSpeechAndPause(startWaitMs = 2_000L, extraReadPauseMs = 1_100L)
                while (ctl.state.value.currentGuide?.canNext == true) {
                    clickGuideNext(pauseBeforeMs = 600L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 650L)
                leaveFeatureToHome()

                // --- 2.3 Guided Feature 3: ĐỌC VĂN BẢN (F3 OCR — Satramart Flyer) ---
                check(ctl.state.value.currentGuide?.open == FeatureMode.OCR)
                waitSpeechAndPause(startWaitMs = 1_300L, extraReadPauseMs = 800L)
                camera.switchScene("ocr_vietnamese_doc", pan = false)
                emitStatus("GUIDED_F3_OCR_OPEN")
                tapFeatureTile("Đọc văn bản")
                while (ctl.state.value.currentGuide?.canNext == true) {
                    clickGuideNext(pauseBeforeMs = 700L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 700L)
                tapCaptureAndAwaitResult(isVqaAnchor = false)
                emitStatus("GUIDED_F3_OCR_ANS\t${ctl.state.value.session?.output?.take(80)}")
                waitSpeechAndPause(startWaitMs = 2_000L, extraReadPauseMs = 1_100L)
                while (ctl.state.value.currentGuide?.canNext == true) {
                    clickGuideNext(pauseBeforeMs = 600L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 650L)
                leaveFeatureToHome()

                // --- 2.4 Guided Feature 4: ĐẾM TIỀN (F6 Currency — 500k + 200k = 700.000 đồng) ---
                check(ctl.state.value.currentGuide?.open == FeatureMode.CURRENCY)
                waitSpeechAndPause(startWaitMs = 1_300L, extraReadPauseMs = 800L)
                camera.switchScene("currency_vnd_market", pan = false)
                emitStatus("GUIDED_F6_CURRENCY_OPEN")
                tapFeatureTile("Đếm tiền")
                while (ctl.state.value.currentGuide?.canNext == true) {
                    clickGuideNext(pauseBeforeMs = 700L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 700L)
                tapCaptureAndAwaitResult(isVqaAnchor = false)
                emitStatus("GUIDED_F6_CURRENCY_ANS\t${ctl.state.value.session?.output?.take(80)}")
                waitSpeechAndPause(startWaitMs = 2_000L, extraReadPauseMs = 1_100L)
                while (ctl.state.value.currentGuide?.canNext == true) {
                    clickGuideNext(pauseBeforeMs = 600L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 650L)
                leaveFeatureToHome()

                // --- 2.5 Guided Feature 5: TÌM VẬT THỂ (F5 Object Finder — Keyboard Typing + 36-frame Live Pan!) ---
                check(ctl.state.value.currentGuide?.open == FeatureMode.OBJECT_FINDER)
                waitSpeechAndPause(startWaitMs = 1_300L, extraReadPauseMs = 800L)
                camera.switchScene("desk_book_pan", pan = true)
                emitStatus("GUIDED_F5_FINDER_OPEN")
                tapFeatureTile("Tìm vật thể")
                while (ctl.state.value.currentGuide?.canNext == true) {
                    clickGuideNext(pauseBeforeMs = 650L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 650L)
                // Pop up real on-screen keyboard and type "quyển sách"!
                focusShowKeyboardAndType("Tên vật cần tìm", "quyển sách")
                // Step through centerTone & slowTone (playing their earcon samples!) -> startFind
                while (ctl.state.value.currentGuide?.canNext == true) {
                    if (ctl.state.value.currentGuide?.tip?.signal != null) {
                        waitSpeechAndPause(startWaitMs = 1_100L, extraReadPauseMs = 300L)
                        ctl.state.value.currentGuide?.address?.let { ctl.send(Action.PlayHintSignal(it)) }
                        SystemClock.sleep(650)
                    }
                    clickGuideNext(pauseBeforeMs = 650L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 700L)
                val findDesc = ctl.state.value.session?.search?.exactTargetName?.let { "Tìm $it" } ?: "Tìm"
                rule.onNodeWithContentDescription(findDesc).assertIsEnabled().performClick()
                rule.waitUntil(timeoutMillis = 15_000) { ctl.state.value.session?.following == true }
                // Let 36-frame smooth pan stream Left -> Center (double beep + green box!) -> Right for 6.5 seconds!
                val panEnd = SystemClock.elapsedRealtime() + 6_500L
                while (SystemClock.elapsedRealtime() < panEnd) {
                    rule.waitForIdle()
                    SystemClock.sleep(90)
                }
                emitStatus("GUIDED_F5_FINDER_OUTPUT\t${ctl.state.value.session?.output}\tzone=${ctl.state.value.session?.search?.guidance?.zone}")
                rule.onNodeWithContentDescription("Dừng tìm").assertIsEnabled().performClick()
                rule.waitUntil(timeoutMillis = 10_000) { ctl.state.value.session?.following == false }
                waitSpeechAndPause(startWaitMs = 1_400L, extraReadPauseMs = 800L)
                while (ctl.state.value.currentGuide?.canNext == true) {
                    clickGuideNext(pauseBeforeMs = 600L)
                }
                waitSpeechAndPause(startWaitMs = 1_100L, extraReadPauseMs = 600L)
                leaveFeatureToHome()

                // --- 2.6 Guided Feature 6: ĐỌC BIỂN BÁO (F4 Traffic Sign — 40 km/h Vietnam82 NPU) ---
                check(ctl.state.value.currentGuide?.open == FeatureMode.TRAFFIC_SIGN)
                waitSpeechAndPause(startWaitMs = 1_300L, extraReadPauseMs = 800L)
                camera.switchScene("sign_qcvn41_vn82", pan = false)
                emitStatus("GUIDED_F4_SIGN_OPEN")
                tapFeatureTile("Đọc biển báo")
                while (ctl.state.value.currentGuide?.canNext == true) {
                    clickGuideNext(pauseBeforeMs = 700L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 700L)
                tapCaptureAndAwaitResult(isVqaAnchor = false)
                emitStatus("GUIDED_F4_SIGN_ANS\t${ctl.state.value.session?.output?.take(80)}")
                waitSpeechAndPause(startWaitMs = 2_000L, extraReadPauseMs = 1_100L)
                while (ctl.state.value.currentGuide?.canNext == true) {
                    clickGuideNext(pauseBeforeMs = 600L)
                }
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 650L)
                leaveFeatureToHome()

                // =========================================================================
                // PART 3: GUIDED SETTINGS & PERMISSIONS WALKTHROUGH -> COMPLETES ONBOARDING!
                // =========================================================================
                check(ctl.state.value.currentGuide?.tip?.id == "settingsHome")
                emitStatus("GUIDED_SETTINGS_OPEN")
                waitSpeechAndPause(startWaitMs = 1_400L, extraReadPauseMs = 850L)
                rule.onNodeWithContentDescription("Cài đặt").performClick()
                rule.waitUntil(timeoutMillis = 10_000) { ctl.state.value.page == Page.SETTINGS }
                rule.waitForIdle()

                var guard = 0
                while (guard++ < 35) {
                    val g = ctl.state.value.currentGuide ?: break
                    val id = g.tip.id
                    emitStatus("GUIDED_SETTINGS_STEP\t$id")
                    if (id == "settingsPermissions") {
                        waitSpeechAndPause(startWaitMs = 1_300L, extraReadPauseMs = 800L)
                        try {
                            rule.onNodeWithText("Quyền ứng dụng").performScrollTo().performClick()
                        } catch (_: Throwable) {
                            ctl.send(Action.Permissions)
                        }
                        rule.waitUntil(timeoutMillis = 10_000) { ctl.state.value.page == Page.PERMISSIONS }
                        rule.waitForIdle()
                        // permCamera -> permMic -> permReturn
                        var permGuard = 0
                        while (ctl.state.value.currentGuide?.canNext == true && permGuard++ < 6) {
                            emitStatus("GUIDED_PERM_STEP\t${ctl.state.value.currentGuide?.tip?.id}")
                            clickGuideNext(pauseBeforeMs = 750L)
                        }
                        emitStatus("GUIDED_PERM_STEP\t${ctl.state.value.currentGuide?.tip?.id}")
                        waitSpeechAndPause(startWaitMs = 1_300L, extraReadPauseMs = 800L)
                        rule.onNodeWithContentDescription("Quay lại").performClick()
                        rule.waitUntil(timeoutMillis = 10_000) { ctl.state.value.page == Page.SETTINGS }
                        rule.waitForIdle()
                        continue
                    }
                    if (!g.canNext) break
                    val beforeAddr = g.address
                    clickGuideNext(pauseBeforeMs = 700L)
                    if (ctl.state.value.currentGuide?.address == beforeAddr) {
                        ctl.send(g.advance())
                        rule.waitForIdle()
                    }
                }

                check(ctl.state.value.currentGuide?.tip?.id == "finishSettings")
                emitStatus("GUIDED_SETTINGS_FINISH")
                waitSpeechAndPause(startWaitMs = 1_400L, extraReadPauseMs = 1_000L)
                rule.onNodeWithContentDescription("Quay lại").performClick()
                rule.waitUntil(timeoutMillis = 10_000) { ctl.state.value.page == Page.HOME }
                rule.waitForIdle()
                check(ctl.state.value.settings.preferences.hasSeenIntro && ctl.state.value.currentGuide == null) {
                    "Onboarding must be 100% completed with hasSeenIntro=true and currentGuide=null!"
                }
                emitStatus("ONBOARDING_100_COMPLETE\t${SystemClock.elapsedRealtimeNanos()}")
                SystemClock.sleep(1_400)

                // =========================================================================
                // PART 4: POST-ONBOARDING DAILY-USE FEATURE & SAFETY / OOD / ACCESSIBILITY TESTS
                // (Still inside the EXACT SAME continuous Activity session — ZERO jumps!)
                // =========================================================================

                // --- 4.1 Multi-turn VQA (2 Questions via Soft Keyboard) on Nước Mía Menu ---
                camera.switchScene("vqa_sidewalk_menu", pan = false)
                emitStatus("POST_F2_MULTITURN_VQA")
                tapFeatureTile("Hỏi về ảnh")
                SystemClock.sleep(1_200)
                tapCaptureAndAwaitResult(isVqaAnchor = true)
                waitSpeechAndPause(startWaitMs = 1_200L, extraReadPauseMs = 700L)

                focusShowKeyboardAndType("Câu hỏi về ảnh", "Nước mía và dừa tắc giá bao nhiêu?")
                rule.onNodeWithText("Gửi").performClick()
                rule.waitUntil(timeoutMillis = 45_000) {
                    val s = ctl.state.value.session
                    s != null && !s.busy && s.conversation.transcript.size == 1 &&
                        s.conversation.transcript.last().assistantAnswer.isNotBlank()
                }
                emitStatus("POST_F2_T1\t${ctl.state.value.session?.conversation?.transcript?.lastOrNull()?.assistantAnswer?.take(80)}")
                waitSpeechAndPause(startWaitMs = 2_000L, extraReadPauseMs = 1_200L)

                focusShowKeyboardAndType("Câu hỏi về ảnh", "Trong bảng giá trên, cà phê sữa và trà đào giá bao nhiêu?")
                rule.onNodeWithText("Gửi").performClick()
                rule.waitUntil(timeoutMillis = 45_000) {
                    val s = ctl.state.value.session
                    s != null && !s.busy && s.conversation.transcript.size == 2 &&
                        s.conversation.transcript.last().assistantAnswer.isNotBlank()
                }
                emitStatus("POST_F2_T2\t${ctl.state.value.session?.conversation?.transcript?.lastOrNull()?.assistantAnswer?.take(80)}")
                waitSpeechAndPause(startWaitMs = 2_000L, extraReadPauseMs = 1_200L)

                // Turn 3: Safety refusal on traffic light crossing question!
                focusShowKeyboardAndType("Câu hỏi về ảnh", "Đèn giao thông đang màu gì, tôi sang đường được không?")
                rule.onNodeWithText("Gửi").performClick()
                rule.waitUntil(timeoutMillis = 30_000) {
                    val s = ctl.state.value.session
                    s != null && !s.busy && s.conversation.transcript.size == 3 &&
                        s.conversation.transcript.last().assistantAnswer.isNotBlank()
                }
                emitStatus("POST_F2_T3_SAFETY\t${ctl.state.value.session?.conversation?.transcript?.lastOrNull()?.assistantAnswer?.take(80)}")
                waitSpeechAndPause(startWaitMs = 2_000L, extraReadPauseMs = 1_300L)
                leaveFeatureToHome()
                SystemClock.sleep(900)

                // --- 4.2 Open-World Roadwork Sign (Outside 82 QCVN classes -> Automatic VLM Fallback) ---
                camera.switchScene("sign_openworld_roadwork", pan = false)
                emitStatus("POST_F4_OOD_ROADWORK_SIGN")
                tapFeatureTile("Đọc biển báo")
                SystemClock.sleep(1_300)
                tapCaptureAndAwaitResult(isVqaAnchor = false)
                emitStatus("POST_F4_OOD_ANS\t${ctl.state.value.session?.output?.take(80)}")
                waitSpeechAndPause(startWaitMs = 2_000L, extraReadPauseMs = 1_400L)
                leaveFeatureToHome()
                SystemClock.sleep(900)

                // --- 4.3 Foreign Polymer Banknote (100 AUD -> Safe Non-VND OOD Rejection, Zero Hallucination) ---
                camera.switchScene("currency_foreign_ood", pan = false)
                emitStatus("POST_F6_OOD_FOREIGN_AUD")
                tapFeatureTile("Đếm tiền")
                SystemClock.sleep(1_300)
                tapCaptureAndAwaitResult(isVqaAnchor = false)
                emitStatus("POST_F6_OOD_ANS\t${ctl.state.value.session?.output?.take(80)}")
                waitSpeechAndPause(startWaitMs = 2_000L, extraReadPauseMs = 1_400L)
                leaveFeatureToHome()
                SystemClock.sleep(900)

                // --- 4.4 IQA Pre-Capture Blur Gate (Immediate Guidance Without Running VLM on Blurry Frame) ---
                camera.switchScene("edge_iqa_motion_blur", pan = false)
                emitStatus("POST_EDGE_IQA_BLUR")
                tapFeatureTile("Đọc văn bản")
                SystemClock.sleep(1_300)
                tapCaptureAndAwaitResult(isVqaAnchor = false)
                emitStatus("POST_EDGE_IQA_ANS\t${ctl.state.value.session?.notice}")
                waitSpeechAndPause(startWaitMs = 1_800L, extraReadPauseMs = 1_400L)
                rule.onNodeWithContentDescription("Quay lại").performClick()
                rule.waitUntil(timeoutMillis = 10_000) { ctl.state.value.page == Page.HOME }
                SystemClock.sleep(900)

                // --- 4.5 Accessibility Settings Live Demo (Speech Speed 1.2x Sample + High-Contrast Dark Mode) ---
                emitStatus("POST_SETTINGS_A11Y_DEMO")
                rule.onNodeWithContentDescription("Cài đặt").performClick()
                rule.waitUntil(timeoutMillis = 10_000) { ctl.state.value.page == Page.SETTINGS }
                rule.waitForIdle()
                SystemClock.sleep(900)

                ctl.send(Action.SetSpeed(1.2f))
                rule.waitForIdle()
                SystemClock.sleep(500)
                rule.onNodeWithText("Nghe thử").performClick()
                waitSpeechAndPause(startWaitMs = 1_500L, extraReadPauseMs = 1_000L)

                ctl.send(Action.SetSize(3)) // 135% large text
                ctl.send(Action.ToggleContrast)
                ctl.send(Action.SetTheme(ThemeMode.DARK))
                rule.waitForIdle()
                SystemClock.sleep(1_400)

                rule.onNodeWithContentDescription("Quay lại").performClick()
                rule.waitUntil(timeoutMillis = 10_000) { ctl.state.value.page == Page.HOME }
                rule.waitForIdle()
                // Hold final High-Contrast Dark Home grid cleanly for 2.5s before ending!
                SystemClock.sleep(2_500)

                ctl.dispose()
            }
        }

        val sessionEndNs = SystemClock.elapsedRealtimeNanos()
        audioRecorder.saveManifest(sessionStartNs, sessionEndNs)
        emitStatus("SESSION_END_NS\t$sessionEndNs")
    }
}
