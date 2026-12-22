package com.visionassistant.measurement

import android.os.Debug
import android.os.Process
import android.system.Os
import android.system.OsConstants
import android.util.Log
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.infrastructure.android.inference.StageRecord
import java.io.File
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import org.json.JSONObject

/** Process memory sampled during a VLM operation, including any overlapping app work. Test APK only. */
internal class VlmProfile(private val job: String? = null) {
    data class Sample(val startUs: Long, val endUs: Long, val pssKiB: Long, val rssKiB: Long?)
    data class Window(val stage: StageRecord, val samples: List<Sample>)

    private val pageKiB = Os.sysconf(OsConstants._SC_PAGESIZE) / 1024L
    private val observations = mutableListOf<Sample>()
    private val executor = Executors.newSingleThreadScheduledExecutor()
    private val sinceUs = System.nanoTime() / 1000L

    init {
        if (job != null) Log.i(TAG, "begin job=$job")
        executor.scheduleWithFixedDelay(::sample, 0, PERIOD_MS, TimeUnit.MILLISECONDS)
    }

    private fun sample() {
        val start = System.nanoTime() / 1000L
        val pss = Debug.getPss()
        val rss = runCatching {
            File("/proc/self/statm").readText().split(' ')[1].toLong() * pageKiB
        }.getOrNull()?.takeIf { it > 0 }
        val end = System.nanoTime() / 1000L
        if (pss > 0) observations.add(Sample(start, end, pss, rss))
    }

    fun finish(stages: List<StageRecord>, report: JSONObject) {
        executor.shutdown()
        try {
            check(executor.awaitTermination(5, TimeUnit.SECONDS))
            val windows = windows(stages.filter { it.recordedUs >= sinceUs }, observations)
            if (windows.isEmpty()) return
            val peaks = JSONArray()
            for ((stage, samples) in windows) {
                val pss = samples.maxOfOrNull { it.pssKiB }
                val rss = samples.mapNotNull { it.rssKiB }.maxOrNull()
                peaks.put(JSONObject().put("sequence", stage.sequence).put("stage", stage.stage)
                    .put("samples", samples.size).put("peak_pss_kib", pss ?: JSONObject.NULL)
                    .put("peak_rss_kib", rss ?: JSONObject.NULL))
                Log.i(TAG, "memory stage=${stage.stage} sequence=${stage.sequence} samples=${samples.size} " +
                    "process_peak_pss_kib=${pss ?: "unobserved"} process_peak_rss_kib=${rss ?: "unobserved"}")
            }
            val matched = windows.flatMap { it.samples }
            report.put("vlm_profile", JSONObject().put("pid", Process.myPid()).put("period_ms", PERIOD_MS)
                .put("scope", "process_during_vlm").put("windows", peaks)
                .put("peak_pss_kib", matched.maxOfOrNull { it.pssKiB } ?: JSONObject.NULL)
                .put("peak_rss_kib", matched.mapNotNull { it.rssKiB }.maxOrNull() ?: JSONObject.NULL))
        } finally {
            if (job != null) Log.i(TAG, "end job=$job")
        }
    }

    companion object {
        private const val TAG = "VaVlm"
        private const val PERIOD_MS = 200L
        private val stagesOfInterest = setOf("load", "image+decode", "continuation")

        // Read the installed metadata independently. Native load logs identify which file was selected.
        fun bundleContexts(root: String) = JSONObject().apply {
            for (name in listOf("genie_config.json", "genie_config_lade.json")) {
                val file = File(root, name)
                if (root.isBlank() || !file.isFile || file.length() == 0L) continue
                val size = runCatching {
                    JSONObject(file.readText()).getJSONObject("dialog").getJSONObject("context").getInt("size")
                }.getOrNull()
                put(name, size ?: JSONObject.NULL)
            }
        }

        // Require the entire read inside the window. Never substitute a value from startup or playback.
        fun windows(records: List<StageRecord>, samples: List<Sample>): List<Window> = records
            .filter { it.model == ModelRole.VISION_LANGUAGE && it.stage in stagesOfInterest }
            .map { stage ->
                val start = stage.recordedUs - stage.elapsedUs
                Window(stage, samples.filter { it.startUs >= start && it.endUs <= stage.recordedUs })
            }
    }
}
