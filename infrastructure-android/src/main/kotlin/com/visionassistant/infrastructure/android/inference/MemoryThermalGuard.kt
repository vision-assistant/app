package com.visionassistant.infrastructure.android.inference

import android.app.ActivityManager
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.res.Configuration
import android.os.Build
import android.os.PowerManager
import androidx.annotation.RequiresApi
import com.visionassistant.domain.task.MemoryPolicy
import com.visionassistant.infrastructure.nativeapi.NativeRuntime
import java.util.concurrent.Executors
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow

internal class MemoryThermalGuard(
    private val context: Context,
    internal val policy: MemoryPolicy = MemoryPolicy(),
    private val safetyMarginMb: Int = policy.safetyMarginMb,
) : ComponentCallbacks2 {
    enum class ThermalLevel(val wireLevel: Int) {
        NORMAL(0),
        THROTTLING(1),
        SEVERE(2),
    }

    @Volatile
    var isThermalThrottling: Boolean = false
        private set

    @Volatile
    var isThermalSevere: Boolean = false
        private set

    @Volatile
    var isMemoryConstrained: Boolean = false
        private set

    val thermalLevel: ThermalLevel
        get() = when {
            isThermalSevere -> ThermalLevel.SEVERE
            isThermalThrottling -> ThermalLevel.THROTTLING
            else -> ThermalLevel.NORMAL
        }

    private val pressure = MutableSharedFlow<Unit>(
        extraBufferCapacity = 1,
        onBufferOverflow = BufferOverflow.DROP_OLDEST,
    )
    val evictions: SharedFlow<Unit> = pressure
    private val thermalExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "va-thermal").apply { isDaemon = true }
    }
    private var thermalListener: Any? = null

    init {
        context.applicationContext.registerComponentCallbacks(this)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
            pm?.let { powerManager ->
                updateThermalStatus(powerManager.currentThermalStatus)
                val listener = PowerManager.OnThermalStatusChangedListener { status ->
                    updateThermalStatus(status)
                }
                val registered = runCatching {
                    powerManager.addThermalStatusListener(thermalExecutor, listener)
                }.recoverCatching {
                    powerManager.addThermalStatusListener(listener)
                }.isSuccess
                if (registered) {
                    thermalListener = listener
                }
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.Q)
    private fun updateThermalStatus(status: Int) {
        isThermalThrottling = status >= PowerManager.THERMAL_STATUS_MODERATE
        isThermalSevere = status >= PowerManager.THERMAL_STATUS_SEVERE
        NativeRuntime.setThermalLevel(thermalLevel.wireLevel)
    }

    fun close() {
        runCatching { context.applicationContext.unregisterComponentCallbacks(this) }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val listener = thermalListener as? PowerManager.OnThermalStatusChangedListener
            thermalListener = null
            if (listener != null) {
                val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager
                runCatching { pm?.removeThermalStatusListener(listener) }
            }
        }
        thermalExecutor.shutdownNow()
    }

    fun readAvailableRamMb(): Int {
        val nativeStats = if (NativeRuntime.isLoaded) NativeRuntime.readMemoryStatsMb() else null
        return nativeStats?.getOrNull(0)?.takeIf { it > 0 } ?: run {
            val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            val mi = ActivityManager.MemoryInfo()
            am?.getMemoryInfo(mi)
            (mi.availMem / (1024L * 1024L)).toInt()
        }
    }

    fun ensureRamBudget(requiredMb: Int): Boolean {
        return readAvailableRamMb() >= (requiredMb + safetyMarginMb)
    }

    fun isLowAvailableRam(): Boolean {
        val availMb = readAvailableRamMb()
        if (availMb > policy.lowRamAvailableMbThreshold) {
            isMemoryConstrained = false
        }
        return isMemoryConstrained || availMb <= policy.lowRamAvailableMbThreshold
    }

    fun shouldEvictVlmForSpecialist(): Boolean =
        isLowAvailableRam() || readAvailableRamMb() < policy.vlmWarmSpecialistMinAvailableMb

    override fun onTrimMemory(level: Int) {
        @Suppress("DEPRECATION")
        val realPressure =
            level in ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW..ComponentCallbacks2.TRIM_MEMORY_RUNNING_CRITICAL ||
                level >= ComponentCallbacks2.TRIM_MEMORY_MODERATE
        if (realPressure) {
            isMemoryConstrained = true
            pressure.tryEmit(Unit)
        }
    }

    override fun onConfigurationChanged(newConfig: Configuration) = Unit

    @Deprecated("Deprecated in ComponentCallbacks")
    override fun onLowMemory() {
        isMemoryConstrained = true
        pressure.tryEmit(Unit)
    }
}
