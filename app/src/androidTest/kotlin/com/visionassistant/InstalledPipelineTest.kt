package com.visionassistant

import android.graphics.BitmapFactory
import android.os.Bundle
import android.os.Debug
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.visionassistant.application.mode.ocr.OcrReadTask
import com.visionassistant.application.mode.scene.SceneDescribeTask
import com.visionassistant.application.mode.vqa.VqaSession
import com.visionassistant.application.workspace.photo.FrameBufferVault
import com.visionassistant.domain.currency.labels.BanknoteHead
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.speech.VietnameseNormalizer
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.infrastructure.android.DataGraph
import com.visionassistant.infrastructure.android.inference.StageRecord
import kotlinx.coroutines.flow.last
import kotlinx.coroutines.runBlocking
import org.junit.Assume.assumeTrue
import org.junit.Test
import org.junit.runner.RunWith

/**
 * Instrumentation uses the target APK's runtime and its already installed model store.
 * The separate test APK contains five fixtures. It never opens the microphone, camera,
 * gallery or a network connection. Output is limited to routing and resource measurements.
 */
@RunWith(AndroidJUnit4::class)
class InstalledPipelineTest {
    private val runner get() = InstrumentationRegistry.getInstrumentation()
    private val services get() = (runner.targetContext.applicationContext as VisionAssistantApplication).services

    @Test
    fun catalogAndDeviceProbe() = runBlocking {
        val data = services
        val profile = data.modelProvisioner.probeDeviceProfile()
        check(profile.totalRamMb > 0)
        check(data.modelStore.loadCatalog().descriptors.keys == ModelRole.entries.toSet())
        check(data.loadCocoLexicon().map { it.classId }.sorted() == (0 until 80).toList())
        check(data.loadObjects365Lexicon().map { it.classId }.sorted() == (0 until 365).toList())
        check(data.loadTrafficSigns().map { it.classId }.sorted() == (0 until 82).toList())
        check(data.loadPromptCatalog().scenePrompt.isNotBlank())
        status("VA_PROFILE\t${profile.recommendedTier}\t${profile.totalRamMb}\t${profile.htpSmokeProbePassed}\t${profile.genieRuntimeReady}")
    }

    @Test
    fun installedModelsUseRealStages() {
        assumeTrue("Explicit opt-in for installed files only",
            InstrumentationRegistry.getArguments().getString("vaInstalled") == "true")
        runBlocking {
            val data = services
            val first = data.recentStages().lastOrNull()?.sequence ?: 0L
            val failures = mutableListOf<String>()
            check(data.modelProvisioner.areAllRequiredBundlesVerified()) {
                "Complete the normal in-app setup on the test device first"
            }
            val store = data.modelStore
            for (id in ModelRole.entries) {
                val d = store.getDescriptor(id)
                check(d.installedTier != null && d.artifactRootPath.isNotEmpty() && d.bundleVersion.isNotEmpty())
            }
            // Isolate model groups. A missing accelerator in one group must not hide other failures.
            suspend fun measure(key: String, block: suspend () -> Unit) {
                val start = SystemClock.elapsedRealtimeNanos()
                val before = Debug.getPss()
                var result = "ok"
                try {
                    block()
                } catch (failure: Exception) {
                    if (failure is kotlinx.coroutines.CancellationException) throw failure
                    result = "failed"
                    failures.add(key)
                } finally {
                    val micros = (SystemClock.elapsedRealtimeNanos() - start) / 1_000
                    status("VA_MEASURE\t$key\t$result\t$micros\t$before\t${Debug.getPss()}")
                }
            }
            try {
                measure("speech") { checkSpeech(data) }
                measure("objects") { checkDetector(data, signs = false) }
                measure("signs") { checkDetector(data, signs = true) }
                measure("currency") { checkMoney(data) }
                measure("scene") { checkVision(data, ocr = false) }
                measure("ocr") { checkVision(data, ocr = true) }
                measure("questions") { checkChat(data) }
            } finally {
                val events = data.recentStages().filter { it.sequence > first }
                status("VA_STAGE\t" + StageRecord.HEADER)
                events.forEach { status("VA_STAGE\t" + it.asTsv()) }
            }
            check(failures.isEmpty()) { "Incomplete checks: ${failures.joinToString()}" }
            val stages = data.recentStages().filter { it.sequence > first && it.status == "ok" }
            check(stages.map { it.model }.toSet() == ModelRole.entries.toSet())
            check(stages.count { it.model == ModelRole.VISION_LANGUAGE && it.stage == "image+decode" } >= 3)
            check(stages.any { it.model == ModelRole.VISION_LANGUAGE && it.stage == "continuation" })
            check(stages.any { it.model == ModelRole.TEXT_TO_SPEECH && it.stage == "espeak+piper_mono" && it.route == "libonnxruntime.so" })
            check(stages.filter { it.model == ModelRole.SPEECH_TO_TEXT }.groupBy { it.call to it.attempt }.values.any { route ->
                route.map { it.stage } in listOf(listOf("frontend", "encoder", "decoder"), listOf("frontend", "encoder", "decoder_kv"))
            })
            check(stages.filter { it.model == ModelRole.BANKNOTE_FUSION }.groupBy { it.call to it.attempt }.values.any { route ->
                route.map { it.stage } == listOf("detector", "classifier") && route.map { it.route }.distinct().size == 1
            })
            status("VA_INSTALLED_OK")
        }
    }

    private fun status(value: String) {
        runner.sendStatus(2, Bundle().apply { putString("stream", "\n$value\n") })
    }

    private suspend fun checkSpeech(data: DataGraph) {
        val engine = data.speechEngine
        try {
            val phrase = VietnameseNormalizer.splitIntoClauses("Có một chiếc cốc ở bên phải.").single()
            val pcm = checkNotNull(engine.synthesizeClausePcm(phrase) { true })
            try {
                check(pcm.size >= 4_410 && pcm.any { it.toInt() != 0 })
                // A synthetic connectivity check. No device input, playback, CER or quality claim.
                val samples = FloatArray((pcm.size.toLong() * 16_000 / 22_050).toInt()) { i ->
                    val pos = i * 22_050.0 / 16_000
                    val left = pos.toInt()
                    val mix = (pos - left).toFloat()
                    (pcm[left] * (1f - mix) + pcm[minOf(left + 1, pcm.lastIndex)] * mix) / 32_768f
                }
                try {
                    val result = engine.transcribePcm16k(samples)
                    check(result.status == SttStatus.SUCCESS && result.transcriptVi.isNotBlank())
                } finally {
                    samples.fill(0f)
                }
            } finally {
                pcm.fill(0)
            }
        } finally {
            engine.releaseCaches()
        }
    }

    private suspend fun checkDetector(data: DataGraph, signs: Boolean) {
        val engine = data.specialistEngine
        val id = if (signs) ModelRole.TRAFFIC_SIGN else ModelRole.OBJECT_DETECTOR
        val desc = data.modelStore.getDescriptor(id)
        val frame = image(if (signs) "bg_sign.webp" else "bg_desk.webp")
        try {
            check(engine.load(desc))
            val boxes = if (signs) {
                val labels = data.loadTrafficSigns().sortedBy { it.classId }.map { it.enKey }
                // The sign illustration produces no VN82 detection on the stable CPU reference.
                engine.detectSignsWithGate(frame, desc, labels).boxes
            } else {
                val labels = data.loadObjectLexicon(desc.perClassThresholds.size).sortedBy { it.classId }.map { it.enLabel }
                engine.detectObjects(frame, desc, labels).also { check(it.isNotEmpty()) }
            }
            check(boxes.all { it.score in 0f..1f && it.boxNorm.area > 0f })
        } finally {
            frame.closeZeroFill()
            engine.unload(id)
        }
    }

    private suspend fun checkMoney(data: DataGraph) {
        val id = ModelRole.BANKNOTE_FUSION
        val engine = data.specialistEngine
        val desc = data.modelStore.getDescriptor(id)
        val head = checkNotNull(desc.banknoteHead)
        val frame = image("bg_money.webp")
        try {
            check(engine.load(desc))
            val notes = engine.detectAndClassifyNotes(frame, desc)
            check(notes.isNotEmpty())
            check(notes.all { note ->
                note.detectorDenomVnd in BanknoteHead.detector &&
                    note.classifierProbsByDenom.keys == head.labels.toSet() &&
                    note.classifierProbsByDenom.values.all { it in 0f..1f } &&
                    (note.nonVndProb != null) == head.hasRejection
            })
        } finally {
            frame.closeZeroFill()
            engine.unload(id)
        }
    }

    private fun verify(result: TaskOutput) {
        check(result.isFinal && result.failureReason == null)
        check(result.streamText.isNotBlank() && !result.isPartialTruncated)
    }

    private suspend fun checkVision(data: DataGraph, ocr: Boolean) {
        val frame = image(if (ocr) "bg_ocr.png" else "bg_room.webp")
        val vlm = data.vlmEngine
        try {
            val prompts = data.loadPromptCatalog()
            val task = if (ocr) OcrReadTask(vlm, data.modelStore, prompts)
                else SceneDescribeTask(vlm, data.modelStore, prompts)
            verify(task.executeSingleShot(frame).last())
        } finally {
            frame.closeZeroFill()
            vlm.unload()
        }
    }

    private suspend fun checkChat(data: DataGraph) {
        val vault = FrameBufferVault()
        val vlm = data.vlmEngine
        val chat = VqaSession(vlm, data.modelStore, vault, data.loadPromptCatalog())
        val frame = image("bg_room.webp")
        vault.replace(frame)
        try {
            verify(chat.askQuestion("Có gì trên bàn?").last())
            verify(chat.askQuestion("Cửa sổ nằm bên nào?").last())
            check(chat.conversationHistory.size == 2)
        } finally {
            chat.clearSession()
            vlm.unload()
        }
        check(frame.isWiped && !chat.hasAnchoredImage && chat.conversationHistory.isEmpty())
    }

    private fun image(name: String): FrameBuffer {
        val bitmap = runner.context.assets.open(name).use {
            checkNotNull(BitmapFactory.decodeStream(it, null, BitmapFactory.Options().apply {
                inScaled = false
                inPreferredConfig = android.graphics.Bitmap.Config.ARGB_8888
            }))
        }
        val w = bitmap.width
        val h = bitmap.height
        val row = IntArray(w)
        val rgb = ByteArray(w * h * 3)
        var next = 0
        try {
            for (y in 0 until h) {
                bitmap.getPixels(row, 0, w, 0, y, w, 1)
                for (argb in row) {
                    rgb[next++] = (argb ushr 16).toByte()
                    rgb[next++] = (argb ushr 8).toByte()
                    rgb[next++] = argb.toByte()
                }
            }
        } finally {
            row.fill(0)
            bitmap.recycle()
        }
        return FrameBuffer(w, h, rgb, SystemClock.elapsedRealtime(), 1L)
    }
}
