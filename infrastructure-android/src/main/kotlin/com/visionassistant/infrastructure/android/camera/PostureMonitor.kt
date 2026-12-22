package com.visionassistant.infrastructure.android.camera

import android.content.Context
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.os.SystemClock
import com.visionassistant.domain.finder.RotationSample
import com.visionassistant.domain.vision.PostureSnapshot
import com.visionassistant.domain.vision.VisionGatePolicy
import kotlin.math.sqrt
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.asSharedFlow

/** All samples use elapsedRealtimeNanos. Never reuse motion measured before a pause. */
internal class MotionWindow(private val durationMs: Long = VisionGatePolicy().postureWindowMs) {
    private companion object {
        // Keep 3x window history so boundary queries always find prior samples cleanly.
        const val HISTORY_RETENTION_MULTIPLIER = 3L
    }

    private data class Sample(val time: Long, val magnitudeSquared: Float)
    private data class AngleSample(val time: Long, val pitch: Float, val roll: Float)
    private val angles = ArrayDeque<AngleSample>()
    private val speeds = ArrayDeque<Sample>()

    @Synchronized fun clear() {
        speeds.clear()
        angles.clear()
    }

    @Synchronized fun angularVelocity(time: Long, x: Float, y: Float, z: Float): Boolean {
        val square = x * x + y * y + z * z
        if (!square.isFinite() || time < 0 || time <= (speeds.lastOrNull()?.time ?: -1L)) return false
        speeds.addLast(Sample(time, square))
        while (speeds.isNotEmpty() && time - speeds.first().time > durationMs * HISTORY_RETENTION_MULTIPLIER) {
            speeds.removeFirst()
        }
        return true
    }

    @Synchronized fun gravity(time: Long, x: Float, y: Float, z: Float) {
        val pitch = CameraTiltEvaluator.computePitchDeg(x, y, z)
        val roll = CameraTiltEvaluator.computeRollDeg(x, y, pitch)
        angles.addLast(AngleSample(time, pitch, roll))
        while (angles.isNotEmpty() && time - angles.first().time > durationMs * HISTORY_RETENTION_MULTIPLIER) {
            angles.removeFirst()
        }
    }

    @Synchronized fun rate(at: Long): RotationSample? {
        var count = 0
        var sum = 0.0
        for (sample in speeds) {
            if (at - sample.time !in 0..durationMs) continue
            count++
            sum += sample.magnitudeSquared
        }
        if (count == 0) return null
        return RotationSample(at, sqrt(sum / count).toFloat())
    }

    @Synchronized fun snapshot(at: Long, policy: VisionGatePolicy): PostureSnapshot {
        val rms = rate(at)?.rmsRadSec ?: 0f
        val angle = angles.lastOrNull { at - it.time in 0..durationMs }
        val pitch = angle?.pitch ?: 0f
        val roll = angle?.roll ?: 0f
        val uprightOk = CameraTiltEvaluator.isUpright(pitch, roll, policy)
        return PostureSnapshot(rms, pitch, rms <= policy.maxGyroRmsRadSec, uprightOk, roll)
    }
}

internal class PostureMonitor(context: Context) : SensorEventListener {
    private val sensors = context.getSystemService(SensorManager::class.java)
    private val recent = MotionWindow()
    // Publish only to an active finder. No extra registration, replay, polling or camera work.
    private val rates = MutableSharedFlow<RotationSample>(
        replay = 0, extraBufferCapacity = 8, onBufferOverflow = BufferOverflow.DROP_OLDEST
    )
    val rotation = rates.asSharedFlow()

    fun start() {
        val manager = sensors ?: return
        val gravity = manager.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: manager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        listOfNotNull(manager.getDefaultSensor(Sensor.TYPE_GYROSCOPE), gravity).forEach {
            manager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI)
        }
    }

    fun stop() {
        sensors?.unregisterListener(this)
        recent.clear()
    }

    fun sampleSnapshot(policy: VisionGatePolicy, at: Long = SystemClock.elapsedRealtime()) = recent.snapshot(at, policy)

    override fun onSensorChanged(event: SensorEvent) {
        val time = normalizeSensorTimestampMs(event.timestamp, SystemClock.elapsedRealtime())
        val v = event.values
        if (v.size < 3) return
        when (event.sensor.type) {
            Sensor.TYPE_GYROSCOPE -> {
                val accepted = recent.angularVelocity(time, v[0], v[1], v[2])
                if (accepted && rates.subscriptionCount.value > 0) recent.rate(time)?.let { rates.tryEmit(it) }
            }
            Sensor.TYPE_GRAVITY, Sensor.TYPE_ACCELEROMETER -> recent.gravity(time, v[0], v[1], v[2])
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) = Unit

    companion object {
        fun normalizeSensorTimestampMs(sensorTimestampNs: Long, elapsedNowMs: Long): Long =
            CameraTiltEvaluator.normalizeSensorTimestampMs(sensorTimestampNs, elapsedNowMs)
    }
}
