package com.visionassistant.measurement

import android.os.Debug
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.visionassistant.VisionAssistantApplication
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.VlmGenerationConfig
import com.visionassistant.domain.vision.VisionGatePolicy
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/** Paired, cold-dialog runs on identical RGB pixels. Identical outputs are inconclusive. */
@RunWith(AndroidJUnit4::class)
class OcrSamplerProbeTest {
    @Test fun compareGreedyPenalties() {
        val args = InstrumentationRegistry.getArguments()
        assumeTrue(args.getString("vaSamplerProbe") == "true")
        val app = InstrumentationRegistry.getInstrumentation().targetContext.applicationContext as VisionAssistantApplication
        val data = app.services
        val dir = File(args.getString("vaMp4Dir") ?: "/data/local/tmp/va_demo_mp4s")
        val clips = JSONObject(File(dir, "scenario_clips.json").readText())
        val file = File(app.cacheDir, "ocr-pairs.json")
        val rows = JSONArray()
        file.writeText("[]")
        runBlocking {
            check(data.modelProvisioner.areAllRequiredBundlesVerified())
            val descriptor = data.modelStore.getDescriptor(ModelRole.VISION_LANGUAGE)
            val system = data.modelStore.loadCatalog().systemSafetyPromptVi
            val prompt = data.loadPromptCatalog().ocrPrompt
            val engine = data.vlmEngine
            val base = VlmGenerationConfig.forMode(FeatureMode.OCR)
            check(base.temperature == 0f && base.topK == 1 && base.topP == 1f && base.seed == 42)
            check(base.contextWindowTokens == 4096 && base.repetitionPenalty == 1.05f)
            try {
                Mp4VideoFrameSource(data.frameSource, dir).use { video ->
                    for (code in listOf("DM-07", "DM-08", "DM-13")) {
                        val clip = clips.getString(code)
                        video.loadClip(clip, startSec = 0.75f, endSec = 0.784f)
                        val frame = video.captureBestFrame(VisionGatePolicy.forMode(FeatureMode.OCR))
                        try {
                            for (penalty in listOf(1f, 1.05f, 1.05f, 1f)) {
                                val cfg = base.copy(repetitionPenalty = penalty)
                                val start = SystemClock.elapsedRealtime()
                                var peak = Debug.getPss()
                                val monitor = launch(Dispatchers.IO) {
                                    while (isActive) {
                                        peak = maxOf(peak, Debug.getPss())
                                        delay(200L)
                                    }
                                }
                                try {
                                    check(engine.load(descriptor, cfg))
                                    val output = engine.generateStream(
                                        frame, system, prompt, resetKvCache = true,
                                        maxTokensOverride = cfg.maxPredictTokens,
                                    ).toList().joinToString("")
                                    monitor.cancelAndJoin()
                                    val row = JSONObject()
                                        .put("clip", clip).put("tier", descriptor.installedTier.toString())
                                        .put("config", cfg.toString()).put("penalty", penalty.toDouble())
                                        .put("processPeakPssKiB", peak)
                                        .put("elapsedMs", SystemClock.elapsedRealtime() - start)
                                        .put("truncated", engine.lastGenerationTruncated)
                                        .put("output", output)
                                    rows.put(row)
                                    file.writeText(rows.toString(2))
                                    check(output.isNotBlank())
                                } finally {
                                    monitor.cancelAndJoin()
                                    engine.markKvCacheDirty()
                                    engine.unload()
                                }
                            }
                        } finally {
                            frame.closeZeroFill()
                        }
                    }
                }
            } finally {
                engine.unload()
            }
        }
    }
}
