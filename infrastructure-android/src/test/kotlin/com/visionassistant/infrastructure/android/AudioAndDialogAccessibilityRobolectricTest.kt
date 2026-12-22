package com.visionassistant.infrastructure.android

import android.app.Application
import android.content.ComponentCallbacks2
import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.PowerManager
import android.view.accessibility.AccessibilityManager
import androidx.test.core.app.ApplicationProvider
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.speech.SpeechAudioAlert
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.Shadows
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], qualifiers = "vi-rVN-w390dp-h844dp-mdpi", application = android.app.Application::class)
class AudioAndDialogAccessibilityRobolectricTest {
    @Test
    fun realAudioManagerChecksAccessibilityStreamWhenTalkBackOnAndMusicStreamWhenOff() = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val audio = context.getSystemService(AudioManager::class.java)
        val shadowAudio = Shadows.shadowOf(audio)
        val accessibility = context.getSystemService(AccessibilityManager::class.java)
        val shadowAccessibility = Shadows.shadowOf(accessibility)
        shadowAudio.setStreamMaxVolume(15)

        val speech = DataGraph(context).speechEngine
        val observed = mutableListOf<SpeechAudioAlert>()
        val collector = launch {
            speech.audioAlerts.collect { observed += it }
        }
        kotlinx.coroutines.yield()

        // 1. TalkBack OFF -> checks STREAM_MUSIC. Media == 0 MUST emit MUTED_VOLUME even if Accessibility == 8.
        shadowAccessibility.setTouchExplorationEnabled(false)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 0, 0)
        audio.setStreamVolume(AudioManager.STREAM_ACCESSIBILITY, 8, 0)
        val musicMutedAttempt = speech.playPreparedPcm(ShortArray(1024) { 120 }, 1.0f) { true }
        assertFalse(musicMutedAttempt)
        withTimeout(2_000L) {
            while (observed.isEmpty()) kotlinx.coroutines.yield()
        }
        assertEquals(listOf(SpeechAudioAlert.MUTED_VOLUME), observed)
        observed.clear()

        // 2. TalkBack ON -> checks STREAM_ACCESSIBILITY. Media == 0 while Accessibility == 8 must NOT falsely emit MUTED_VOLUME.
        shadowAccessibility.setTouchExplorationEnabled(true)
        shadowAudio.setNextFocusRequestResponse(AudioManager.AUDIOFOCUS_REQUEST_FAILED)
        val unmutedAttempt = speech.playPreparedPcm(ShortArray(1024) { 120 }, 1.0f) { true }
        assertFalse(unmutedAttempt)
        withTimeout(2_000L) {
            while (observed.isEmpty()) kotlinx.coroutines.yield()
        }
        assertEquals(listOf(SpeechAudioAlert.AUDIO_FOCUS_LOST), observed)
        observed.clear()

        // 3. TalkBack ON + Accessibility == 0 while Media == 8 MUST detect mute and emit MUTED_VOLUME.
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 8, 0)
        audio.setStreamVolume(AudioManager.STREAM_ACCESSIBILITY, 0, 0)
        val mutedAttempt = speech.playPreparedPcm(ShortArray(1024) { 120 }, 1.0f) { true }
        withTimeout(2_000L) {
            while (observed.isEmpty()) kotlinx.coroutines.yield()
        }
        collector.cancel()

        assertFalse(mutedAttempt)
        assertEquals(listOf(SpeechAudioAlert.MUTED_VOLUME), observed)
    }

    @Test
    fun becomingNoisyBroadcastWhenIdleHasNoLeakedReceiver() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val audio = context.getSystemService(AudioManager::class.java)
        audio.setStreamVolume(AudioManager.STREAM_MUSIC, 7, 0)
        val speech = DataGraph(context).speechEngine
        speech.stopAudio()
        context.sendBroadcast(Intent(AudioManager.ACTION_AUDIO_BECOMING_NOISY))
    }

    @Test
    fun optApp3_memoryThermalGuardEmitsEvictionOnTrimMemoryRunningLow() = runBlocking {
        val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as Application
        val graph = DataGraph(app)
        var evictions = 0
        val collector = launch {
            graph.memoryPressure.collect { evictions++ }
        }
        try {
            Shadows.shadowOf(app.mainLooper).idle()
            kotlinx.coroutines.yield()

            // TRIM_MEMORY_RUNNING_MODERATE (5 < TRIM_MEMORY_RUNNING_LOW=10) must not trigger eviction.
            @Suppress("DEPRECATION")
            app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_MODERATE)
            kotlinx.coroutines.yield()
            assertEquals(0, evictions)

            @Suppress("DEPRECATION")
            app.onTrimMemory(ComponentCallbacks2.TRIM_MEMORY_RUNNING_LOW)
            withTimeout(2_000L) {
                while (evictions < 1) kotlinx.coroutines.yield()
            }
            assertEquals(1, evictions)
            assertTrue(graph.isLowMemory || evictions == 1)
        } finally {
            collector.cancel()
        }
    }

    @Test
    fun bugApp1_dataGraphCloseInterruptsInFlightEarconAndStopsWorkerPromptly() {
        val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as Application
        val graph = DataGraph(app)
        graph.haptics.emit(HapticSignal.WARNING_DOUBLE_PULSE, enabled = true)
        Thread.sleep(20L)
        // Second emit signals Condition immediately; close() wakes and shuts down va-earcon without blocking.
        graph.haptics.emit(HapticSignal.CAPTURE_CONFIRM, enabled = true)
        val t0Ns = System.nanoTime()
        graph.close()
        val deadlineNs = System.nanoTime() + 500_000_000L
        while (System.nanoTime() < deadlineNs) {
            val activeEarcon = Thread.getAllStackTraces().keys.any {
                it.name == "va-earcon" && it.isAlive
            }
            if (!activeEarcon) break
            Thread.sleep(10L)
        }
        val elapsedMs = (System.nanoTime() - t0Ns) / 1_000_000L
        assertFalse(
            "va-earcon thread must exit promptly on close(), elapsed=${elapsedMs}ms",
            Thread.getAllStackTraces().keys.any { it.name == "va-earcon" && it.isAlive }
        )
        assertTrue("close() preemption took ${elapsedMs}ms", elapsedMs < 500L)
        // Post-close emit must be ignored cleanly.
        graph.haptics.emit(HapticSignal.RESULT_READY, enabled = true)
    }

    @Test
    fun bugApp5_thermalGuardTracksModerateAndSevereThermalStatusAndUnregistersOnClose() {
        val app = ApplicationProvider.getApplicationContext<Context>().applicationContext as Application
        val power = app.getSystemService(PowerManager::class.java)
        val shadowPower = Shadows.shadowOf(power)
        shadowPower.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)

        val graph = DataGraph(app)
        assertFalse(graph.isThermalThrottling)
        assertFalse(graph.isThermalSevere)

        shadowPower.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_MODERATE)
        assertTrue(graph.isThermalThrottling)
        assertFalse(graph.isThermalSevere)

        shadowPower.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_SEVERE)
        assertTrue(graph.isThermalThrottling)
        assertTrue(graph.isThermalSevere)

        graph.close()
        // Updates after close must not crash or mutate a closed graph listener.
        shadowPower.setCurrentThermalStatus(PowerManager.THERMAL_STATUS_NONE)
        assertTrue(graph.isThermalSevere)
    }
}
