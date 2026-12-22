package com.visionassistant.e2e

import android.os.Debug
import android.os.SystemClock
import com.visionassistant.domain.task.timing.SessionTimingPolicy
import com.visionassistant.domain.vision.VisionGatePolicy
import com.visionassistant.infrastructure.android.DataGraph
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

internal class DatasetRunner(
    private val data: DataGraph,
    private val vision: DatasetVision,
    private val scope: String,
    private val directory: File?,
) {
    private val speech = data.speechEngine
    private val gate = VisionGatePolicy()
    private val clauseLimit = SessionTimingPolicy().ttsMaxClauseChars
    private val latencies = mutableListOf<Double>()
    private var total = 0
    private var succeeded = 0
    private var peakPss = readProcessPssMb()

    suspend fun evaluate(row: JSONObject): JSONObject {
        total++
        val task = row.optString("task", "scene").lowercase()
        val result = JSONObject().put("id", row.optString("id", "sample_$total"))
            .put("task", task).put("scope", scope)
        val previous = data.recentStages().lastOrNull()?.sequence ?: 0L
        val started = SystemClock.elapsedRealtimeNanos()
        val status = when (task) {
            "stt" -> transcribe(row, result)
            "tts" -> synthesize(row, result)
            else -> processImage(task, row, result)
        }
        val duration = elapsed(started)
        val pss = readProcessPssMb()
        peakPss = maxOf(peakPss, pss)
        if (status == "ok") {
            succeeded++
            if (task != "stt") latencies += duration
        }
        // Keep the original file contract. This clock ends at synthesis, before playback.
        val stages = data.recentStages().filter { it.sequence > previous }
        return result.put("status", status).put("glass_to_voice_ms", duration).put("pss_mb", pss)
            .put("stages", JSONArray(stages.map { it.asTsv() }))
            .put("stages_truncated", stages.isNotEmpty() && stages.first().sequence != previous + 1L)
    }

    private suspend fun transcribe(row: JSONObject, out: JSONObject): String {
        val path = resolve(row.optString("wav_path"))
        val transcript = transcribeDataset(speech, path?.takeIf(File::isFile)?.readBytes())
        out.put("wav_samples", transcript.samples).put("wav_rms", transcript.rms)
            .put("transcript_vi", transcript.text).put("infer_ms", transcript.inferMs)
        return transcript.status
    }

    private suspend fun synthesize(row: JSONObject, out: JSONObject): String {
        val text = row.optString("text_vi")
        val speed = row.optDouble("speed_scale", 1.0).toFloat()
        val stats = measureClausesTts(speech, text, speed, clauseLimit)
        out.put("spoken_text", text).put("iqa_ms", 0.0).put("infer_ms", 0.0).put("post_ms", 0.0)
        out.addSpeech(stats)
        return when {
            !stats.ttsReady -> "tts_not_ready"
            !stats.complete -> "tts_incomplete"
            else -> "ok"
        }
    }

    private suspend fun processImage(task: String, row: JSONObject, out: JSONObject): String {
        val path = row.optString("image_path")
        val decoded = resolve(path)?.takeIf(File::isFile)?.let { decodeUprightFrame(it, total.toLong()) }
        if (decoded == null) {
            out.put("image_path", path)
            return "image_missing"
        }
        val frame = decoded.frame
        try {
            out.put("exif_rotation_deg", decoded.exifRotationDeg)
                .put("width_px", frame.widthPx).put("height_px", frame.heightPx)
            val start = SystemClock.elapsedRealtimeNanos()
            val quality = data.frameSource.evaluateQuality(frame, gate, strictGlare = task == "currency")
            out.put("iqa_ms", elapsed(start)).put("iqa_passed", quality.passed)
                .put("iqa_issue", quality.guidanceReason.name)
                .put("laplacian_var", quality.laplacianP90.toDouble()).put("mean_luma", quality.meanLuma.toDouble())
            val prediction = vision.evaluate(task, frame, row, out)
            val voice = !row.optBoolean("skip_tts", false) && prediction.text.isNotBlank()
            val stats = if (voice) measureClausesTts(speech, prediction.text, 1f, clauseLimit)
                else SpeechMeasure(speech.isTtsReady)
            out.put("spoken_text", prediction.text).put("infer_ms", prediction.inferenceMs)
                .put("post_ms", prediction.postMs).put("tts_requested", voice)
            out.addSpeech(stats)
            return prediction.status
        } finally {
            frame.closeZeroFill()
        }
    }

    private fun JSONObject.addSpeech(stats: SpeechMeasure) {
        put("tts_ready", stats.ttsReady).put("tts_complete", stats.complete)
            .put("tts_ttfa_ms", stats.ttfaMs).put("tts_total_ms", stats.totalSynthesisMs)
            .put("pcm_samples", stats.totalSamples).put("max_pcm_step", stats.maxStep)
    }

    private fun resolve(path: String): File? = if (path.isBlank()) null else File(path).let {
        if (it.isAbsolute || it.exists() || directory == null) it else File(directory, path)
    }

    fun report(): JSONObject {
        val sorted = latencies.sorted()
        fun percentile(p: Double) = if (sorted.isEmpty()) 0.0 else sorted[(p * sorted.lastIndex).toInt()]
        return JSONObject().put("status", "ok").put("scope", scope)
            .put("samples_total", total).put("samples_ok", succeeded)
            .put("glass_to_voice_p50_ms", percentile(0.50)).put("glass_to_voice_p95_ms", percentile(0.95))
            .put("timing_scope", "dataset_row_through_synthesis_without_playback")
            .put("peak_pss_mb", peakPss)
    }

    private fun elapsed(start: Long) = nanosToMs(SystemClock.elapsedRealtimeNanos() - start)
}

internal fun readProcessPssMb(): Double {
    val memory = Debug.MemoryInfo()
    Debug.getMemoryInfo(memory)
    return maxOf(memory.totalPss.toLong(), Debug.getPss()).toDouble() / 1024.0
}
