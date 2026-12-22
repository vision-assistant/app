package com.visionassistant.measurement

import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.BatteryManager
import android.os.Build
import android.os.Debug
import android.os.Handler
import android.os.HandlerThread
import android.os.PowerManager
import android.os.Process
import android.provider.Settings
import android.view.FrameMetrics
import android.view.Window
import java.io.File
import org.json.JSONArray
import org.json.JSONObject

/** Observation belongs to the test APK. Never collect camera pixels, user text or an Android ID. */
internal class DeviceSamples(
    private val context: Context,
    private val throttled: () -> Boolean,
) : AutoCloseable {
    private val memory = context.getSystemService(ActivityManager::class.java)
    private val power = context.getSystemService(PowerManager::class.java)
    private val battery = context.getSystemService(BatteryManager::class.java)
    private val jvm = Runtime.getRuntime()
    private val worker = HandlerThread("journey-samples").apply { start() }
    private val handler = Handler(worker.looper)
    private val rows = JSONArray()
    private var window: Window? = null
    private val draws = mutableListOf<Long>()
    private var missed = 0
    private var withDeadline = 0
    private var droppedReports = 0
    private var closed = false
    private val listener = Window.OnFrameMetricsAvailableListener { _, metrics, dropped ->
        droppedReports += dropped
        val duration = metrics.getMetric(FrameMetrics.TOTAL_DURATION)
        if (duration > 0) {
            draws += duration / 1000L
            if (Build.VERSION.SDK_INT >= 31) {
                val budget = metrics.getMetric(FrameMetrics.DEADLINE)
                if (budget > 0) {
                    withDeadline++
                    if (duration > budget) missed++
                }
            }
        }
    }
    private val periodic = object : Runnable {
        override fun run() {
            sample("tick")
            handler.postDelayed(this, PERIOD_MS)
        }
    }

    fun attach(host: Window) {
        check(window == null)
        if (host.decorView.isHardwareAccelerated) {
            host.addOnFrameMetricsAvailableListener(listener, handler)
            window = host
        }
        handler.postDelayed(periodic, PERIOD_MS)
    }

    fun hardware(): JSONObject {
        val memoryInfo = ActivityManager.MemoryInfo().also { memory?.getMemoryInfo(it) }
        return JSONObject().put("manufacturer", Build.MANUFACTURER).put("board", Build.BOARD)
            .put("hardware", Build.HARDWARE).put("android", Build.VERSION.RELEASE)
            .put("abi", Build.SUPPORTED_ABIS.first()).put("cores_available", jvm.availableProcessors())
            .put("total_ram_kib", memoryInfo.totalMem / 1024).put("heap_limit_kib", jvm.maxMemory() / 1024)
            .put("sampling_period_ms", PERIOD_MS).put("power_save", power?.isPowerSaveMode)
            .put("brightness_setting", Settings.System.getInt(context.contentResolver,
                Settings.System.SCREEN_BRIGHTNESS, -1).takeIf { it >= 0 })
            .apply {
                if (Build.VERSION.SDK_INT >= 31) {
                    put("soc", Build.SOC_MODEL)
                    put("soc_manufacturer", Build.SOC_MANUFACTURER)
                }
            }
    }

    @Synchronized
    fun sample(label: String) {
        if (closed) return
        val start = System.nanoTime()
        val info = ActivityManager.MemoryInfo().also { memory?.getMemoryInfo(it) }
        val row = JSONObject().put("k", label).put("us", start / 1000)
            .put("cpu_ms", Process.getElapsedCpuTime()).put("throttled", throttled())
            .put("pss_kib", Debug.getPss()).put("java_used_kib", (jvm.totalMemory() - jvm.freeMemory()) / 1024)
            .put("native_used_kib", Debug.getNativeHeapAllocatedSize() / 1024)
            .put("available_kib", info.availMem / 1024).put("disk_free_bytes", context.filesDir.usableSpace)
            .put("low_memory", info.lowMemory)
        if (Build.VERSION.SDK_INT >= 29) row.put("thermal_status", power?.currentThermalStatus)
        // These counters describe the whole device and may be unavailable on a given OEM.
        battery?.let {
            val energy = it.getLongProperty(BatteryManager.BATTERY_PROPERTY_ENERGY_COUNTER)
            if (energy > 0) row.put("battery_remaining_nwh", energy)
            val current = it.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW)
            if (current != Int.MIN_VALUE) row.put("battery_current_ua", current)
        }
        val status = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
        if (status != null) {
            if (status.hasExtra(BatteryManager.EXTRA_TEMPERATURE))
                row.put("battery_deci_c", status.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, 0))
            if (status.hasExtra(BatteryManager.EXTRA_VOLTAGE))
                row.put("voltage_mv", status.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0))
            row.put("plugged", status.getIntExtra(BatteryManager.EXTRA_PLUGGED, -1))
        }
        row.put("read_us", (System.nanoTime() - start) / 1000)
        rows.put(row)
    }

    fun detach() {
        window?.removeOnFrameMetricsAvailableListener(listener)
        window = null
        handler.removeCallbacks(periodic)
    }

    override fun close() {
        synchronized(this) { closed = true }
        worker.quitSafely()
        worker.join()
    }

    fun writeTo(report: JSONObject) {
        check(!worker.isAlive)
        val ordered = draws.sorted()
        val frames = JSONObject().put("count", draws.size).put("reports_lost", droppedReports)
            .put("with_deadline", withDeadline)
        if (withDeadline > 0) frames.put("late", missed)
        if (ordered.isNotEmpty()) {
            frames.put("p50_us", ordered[(ordered.size * 50 - 1) / 100])
            frames.put("p95_us", ordered[(ordered.size * 95 - 1) / 100])
        }
        report.put("pss", rows).put("ui_frames", frames)
    }

    private companion object {
        const val PERIOD_MS = 1000L
    }
}
