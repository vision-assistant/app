package com.visionassistant.measurement

import android.content.pm.ApplicationInfo
import android.content.pm.PackageManager
import android.os.Build
import android.os.SystemClock
import android.view.ViewTreeObserver
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.Image
import androidx.compose.runtime.*
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.test.junit4.createEmptyComposeRule
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.lifecycleScope
import androidx.test.core.app.ActivityScenario
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.visionassistant.*
import com.visionassistant.WithPhotoDecoder
import com.visionassistant.application.api.Access
import com.visionassistant.application.api.Action
import com.visionassistant.application.api.DeviceAccess
import com.visionassistant.application.api.Feed
import com.visionassistant.application.api.Page
import com.visionassistant.application.api.Workspace
import com.visionassistant.application.bootstrap.AssistantController
import com.visionassistant.application.bootstrap.Definitions
import com.visionassistant.application.bootstrap.FeatureServices
import com.visionassistant.application.fixture.Encounter
import com.visionassistant.application.fixture.Journey
import com.visionassistant.application.fixture.JourneyTimeline
import com.visionassistant.application.port.delivery.ModelProvisioner
import com.visionassistant.application.port.storage.PreferencesStore
import com.visionassistant.domain.task.AppPreferences
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.ProvisionProgress
import com.visionassistant.domain.task.result.CurrencyResult
import com.visionassistant.domain.task.result.SignResult
import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.infrastructure.android.DataGraph
import com.visionassistant.presentation.shell.AssistantApp
import java.io.File
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** Device-side half of tools/e2e.py. No provider, intent extra, shared storage or network listener. */
@RunWith(AndroidJUnit4::class)
class AppJourneyTest {
    @get:Rule val rule = createEmptyComposeRule()
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val app get() = runner.targetContext.applicationContext as VisionAssistantApplication
    private val timeline = JourneyTimeline()
    private val report = JSONObject()
    private val answers = JSONArray()
    private lateinit var samples: DeviceSamples
    private var vlmProfile: VlmProfile? = null
    private lateinit var ctl: AssistantController
    private lateinit var data: DataGraph
    private var first = 0L
    private var replay = false
    private var phase = "preflight"

    @Test fun measure() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue("Run explicitly on a prepared test device", args.getString("vaJourney") == "true")
        check(app.applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0)
        check(Build.SUPPORTED_ABIS.any { it == "arm64-v8a" })
        val folder = File(app.cacheDir, "ui-measure").canonicalFile
        val key = requireNotNull(args.getString("vaJob"))
        val job = JSONObject(checkedFile(folder, key, "job", 2L..8192L).toString(Charsets.UTF_8))
        require(job.getInt("schema") == 1 && job.getString("source") in listOf("camera", "rgb"))
        val output = File(folder, "$key.result")
        check(!output.exists() && output.canonicalFile == output)
        replay = job.getString("source") == "rgb"
        val plan = Journey(FeatureMode.entries.single { it.routeKey == job.getString("route") },
            job.optString("typed"), job.optString("followup"), job.optBoolean("dictation"))
        check(args.getString("vaAudio") == "true") { "The app may play sound" }
        data = app.services
        report.put("schema", 1).put("job_sha256", key).put("source", job.getString("source"))
            .put("route", plan.feature.routeKey).put("sdk", Build.VERSION.SDK_INT)
            .put("device", Build.MODEL).put("clock", "System.nanoTime us")
        var completed = false
        samples = DeviceSamples(app) { data.isThermalThrottling }
        try {
            report.put("hardware", samples.hardware())
            runBlocking {
                check(data.modelProvisioner.areAllRequiredBundlesVerified())
                val releases = JSONObject()
                for (id in ModelRole.entries) {
                    val descriptor = data.modelStore.getDescriptor(id)
                    val release = JSONObject().put("tier", requireNotNull(descriptor.installedTier).name)
                        .put("version", descriptor.bundleVersion)
                    if (id == ModelRole.VISION_LANGUAGE && plan.feature.usesVlmPrimary) {
                        release.put("genie_contexts", VlmProfile.bundleContexts(descriptor.artifactRootPath))
                    }
                    releases.put(id.wireId, release)
                }
                report.put("releases", releases)
                if (!replay) {
                    check(app.checkSelfPermission(android.Manifest.permission.CAMERA) == PackageManager.PERMISSION_GRANTED)
                    if (plan.dictation) check(app.checkSelfPermission(android.Manifest.permission.RECORD_AUDIO) ==
                        PackageManager.PERMISSION_GRANTED)
                    val settings = data.preferencesStore.preferencesFlow.first()
                    check(!settings.showGuides || settings.hasSeenIntro)
                }
            }
            phase = "launch"
            first = data.recentStages().lastOrNull()?.sequence ?: 0L
            timeline.once("activity_request")
            val result = if (replay) {
                FrameReplay(data.frameSource, folder, job, timeline).use { camera ->
                    val voice = if (plan.dictation) MicrophoneReplay(data.speechEngine, folder, job, timeline) else null
                    voice.use {
                        ActivityScenario.launch(ComponentActivity::class.java).use { activity ->
                            activity.onActivity { host -> connect(host, camera, voice) }
                            try { drive(plan) } finally {
                            activity.onActivity { samples.detach(); ctl.dispose() }
                            report.put("frames_delivered", camera.delivered)
                        }
                        }
                    }
                }
            } else {
                ActivityScenario.launch(MainActivity::class.java).use { activity ->
                    activity.onActivity { host -> connect(host, null, null) }
                    try { drive(plan) } finally { activity.onActivity { samples.detach() } }
                }
            }
            report.put("outcome", result.name)
            completed = true
        } catch (error: Throwable) {
            // Never serialize a Compose assertion, a stack trace, the on-screen text or a microphone
            // transcript from a live device. The caller still gets a failed sample at the correct ID.
            report.put("outcome", "HARNESS_ERROR").put("fault", error.javaClass.simpleName).put("phase", phase)
        } finally {
            val stages = data.recentStages().filter { it.sequence > first }
            vlmProfile?.finish(stages, report)
            timeline.once("end")
            report.put("sequence_before", first).put("stages", JSONArray(stages.map { it.asTsv() }))
            report.put("timeline", JSONArray(timeline.snapshot().map { JSONObject().put("k", it.key).put("us", it.timeUs) }))
            samples.close()
            samples.writeTo(report)
            report.put("answers", answers)
            output.writeText(report.toString())
        }
        check(completed) { "UI measurement failed at $phase" }
    }

    private fun connect(host: ComponentActivity, replayCamera: FrameReplay?, mic: MicrophoneReplay?) {
        ctl = if (replayCamera == null) ViewModelProvider(host)[AssistantModel::class.java].controller
            else replayController(host, replayCamera, mic)
        samples.attach(host.window)
        val listener = ViewTreeObserver.OnDrawListener { timeline.draw() }
        val tree = host.window.decorView.viewTreeObserver
        tree.addOnDrawListener(listener)
        host.lifecycleScope.launch {
            try { ctl.state.collect(timeline::observe) }
            finally { if (tree.isAlive) tree.removeOnDrawListener(listener) }
        }
    }

    private fun replayController(host: ComponentActivity, camera: FrameReplay, mic: MicrophoneReplay?): AssistantController {
        val store = object : PreferencesStore by data.preferencesStore {
            override val preferencesFlow = flowOf(AppPreferences(
                hasSeenIntro = true, showGuides = false, autoReadResult = true))
        }
        // No downloads in the replay process, even if a file disappears during validation.
        val installed = object : ModelProvisioner by data.modelProvisioner {
            override fun ensureAllBundlesReady(wifiOnly: Boolean): Flow<ProvisionProgress> = error("Install first")
            override fun ensurePortableVlm(wifiOnly: Boolean): Flow<ProvisionProgress> = error("Install first")
        }
        val controller = AssistantController(host.lifecycleScope, store, installed, data.modelSmoke) {
            withContext(Dispatchers.IO) {
                val finderClasses = data.modelStore.getDescriptor(ModelRole.OBJECT_DETECTOR).perClassThresholds.size
                FeatureServices(
                    camera, data.vlmEngine, data.specialistEngine, mic ?: data.speechEngine,
                    data.modelStore, data.haptics, Definitions(data.loadPromptCatalog(),
                        data.loadObjectLexicon(finderClasses), data.loadTrafficSigns()), { data.isThermalThrottling },
                    SystemClock::elapsedRealtime, Dispatchers.Default,
                    lowMemory = { data.isLowMemory },
                    setupCueSpeaker = data.setupCueSpeaker,
                    thermalSevere = { data.isThermalSevere },
                )
            }
        }
        controller.foreground(DeviceAccess(Access.GRANTED, if (mic == null) Access.UNAVAILABLE else Access.GRANTED))
        host.lifecycleScope.launch { data.memoryPressure.collect { controller.trimMemory() } }
        val clicks = com.visionassistant.presentation.input.WorkspaceInput()
        host.setContent {
            WithPhotoDecoder(controller.photos) {
                val state by controller.state.collectAsStateWithLifecycle()
                AssistantApp(state, { action ->
                    clicks.activate(action, SystemClock.uptimeMillis(), controller::send)
                }) { modifier ->
                    val binding = state.session?.bindGeneration
                    val preview by camera.preview.collectAsStateWithLifecycle()
                    Image(preview.asImageBitmap(), null, modifier, contentScale = ContentScale.Crop)
                    LaunchedEffect(binding) {
                        if (binding != null) {
                            launch { camera.playApproachPreview() }
                            delay(850L)
                            controller.send(Action.CameraState(binding, Feed.READY))
                        }
                    }
                }
            }
        }
        return controller
    }

    private fun drive(plan: Journey): Encounter {
        phase = "home"
        rule.waitUntil(timeoutMillis = 240_000) { ctl.state.value.let { it.page == Page.HOME || it.setup.failed } }
        val home = ctl.state.value
        check(home.setup.ready && home.setup.smoke?.accepted == true)
        timeline.once("home_ready")
        report.put("auto_read", home.settings.preferences.autoReadResult).put("touch_exploration", home.settings.access.touchExploration)
            .put("guides", home.settings.preferences.showGuides).put("speech_speed", home.settings.preferences.speechSpeedScale.toDouble())
        samples.sample("home")
        if (plan.feature.usesVlmPrimary || plan.feature == FeatureMode.TRAFFIC_SIGN ||
            plan.feature == FeatureMode.OBJECT_FINDER
        ) vlmProfile = VlmProfile(report.getString("job_sha256"))
        phase = "driver"
        val driver = JourneyDriver(rule, { ctl.state.value }, timeline, observedDraft = { text ->
            if (replay) report.put("transcript", text)
        })
        val result = driver.run(plan) { step, s ->
            phase = step
            samples.sample(step)
            val entry = JSONObject().put("step", step).put("tone", s.noticeTone.name)
                .put("turns", s.conversation.transcript.size).put("reduced_context", s.conversation.reducedContext)
            if (replay) {
                entry.put("text", s.replayText)
                entry.put("question", s.conversation.transcript.lastOrNull()?.userQuestion.orEmpty())
                evidence(entry, s)
            }
            answers.put(entry)
            // Do not turn a missing speech marker into zero latency. A user can turn auto-read
            // off or cede automatic narration to an accessibility service on a live device.
            if (home.settings.preferences.autoReadResult && !home.settings.access.touchExploration) {
                // Exclude the search introduction and waiting messages from result audio.
                val visible = timeline.snapshot().first {
                    it.key == step + "_first_text" || it.key == step + "_state"
                }.timeUs
                val bound = SystemClock.elapsedRealtime() + 30_000
                while (SystemClock.elapsedRealtime() < bound) {
                    val events = data.recentStages().filter { it.sequence > first && it.recordedUs >= visible }
                    val synthesis = events.firstOrNull { it.stage == "espeak+piper_mono" }
                    if (synthesis != null && events.any { it.sequence > synthesis.sequence && it.stage == "playback_head" }) break
                    if (!ctl.state.value.playback.speaking && synthesis != null) break
                    SystemClock.sleep(40)
                }
            }
            phase = "driver"
        }
        samples.sample("after")
        if (result != Encounter.RESULT) {
            val s = ctl.state.value.session
            report.put("tone", s?.noticeTone?.name.orEmpty())
            if (replay) report.put("notice", s?.notice.orEmpty())
        }
        return result
    }

    private fun evidence(entry: JSONObject, s: Workspace) {
        when (val ev = s.evidence) {
            is CurrencyResult -> {
                val counts = JSONObject()
                ev.denominationCounts.forEach { counts.put(it.denominationVnd.toString(), it.count) }
                entry.put("money", JSONObject().put("outcome", ev.outcome.name).put("counts", counts)
                    .put("vnd", ev.totalConfirmedVnd).put("ambiguous", ev.ambiguousNoteCount)
                    .put("non_vnd", ev.hasRejectedNonVnd).put("overlap_warning", ev.overlapWarning))
            }
            is SignResult.RoadSignsDetected -> entry.put("signs", JSONArray(ev.signs.map { box(it.detection) }))
            is SignResult -> entry.put("sign_state", when (ev) {
                SignResult.NoSignDetected -> "no_sign"
                SignResult.SafetyLightBlocked -> "safety"
                SignResult.ModelMissing -> "unavailable"
                is SignResult.PublicSignDescription -> "description"
                is SignResult.RoadSignsDetected -> "detected"
            })
            null -> Unit
        }
        s.search.guidance?.let {
            entry.put("finder", JSONObject().put("zone", it.zone.name).put("matched", it.matchingCount)
                .put("target", it.targetNameVi).put("boxes", JSONArray(it.visibleBoxes.map(::box))))
        }
    }

    private fun box(d: DetectionBox) = JSONObject().put("id", d.classId).put("score", d.score.toDouble())
        .put("ltrb", JSONArray(with(d.boxNorm) { listOf(left, top, right, bottom) }))
}
