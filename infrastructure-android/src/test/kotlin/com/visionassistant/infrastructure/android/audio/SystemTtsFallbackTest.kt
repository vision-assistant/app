package com.visionassistant.infrastructure.android.audio

import android.media.AudioAttributes
import android.speech.tts.TextToSpeech
import java.util.Locale
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class SystemTtsFallbackTest {
    private class FakeTtsHandle(
        private val viAvailable: Int = TextToSpeech.LANG_AVAILABLE,
    ) : SystemTtsHandle {
        val locales = mutableListOf<Locale>()
        val attributes = mutableListOf<AudioAttributes>()
        val rates = mutableListOf<Float>()
        val spoken = mutableListOf<String>()
        var stopCalls = 0
        var shutdownCalls = 0

        override fun isLanguageAvailable(locale: Locale): Int =
            if (locale.language == "vi") viAvailable else TextToSpeech.LANG_NOT_SUPPORTED

        override fun setLanguage(locale: Locale): Int {
            locales += locale
            return TextToSpeech.LANG_AVAILABLE
        }

        override fun setAudioAttributes(attributes: AudioAttributes) {
            this.attributes += attributes
        }

        override fun setSpeechRate(rate: Float) {
            rates += rate
        }

        override fun speakFlush(text: String, utteranceId: String) {
            spoken += text
        }

        override fun stop() {
            stopCalls++
        }

        override fun shutdown() {
            shutdownCalls++
        }
    }

    @Test
    fun lazyInitQueuesLatestCueOnlyAndShutsDownPermanently() {
        val fake = FakeTtsHandle()
        var initCallback: ((Int) -> Unit)? = null
        var createCalls = 0
        val speaker = SystemTtsFallback { onInit ->
            createCalls++
            initCallback = onInit
            fake
        }

        // Lazy: zero engine allocation before first setup cue.
        assertEquals(0, createCalls)

        // Two cues emitted before TTS finishes initializing -> keeps only latest cue.
        speaker.speakSetupCue("Đang bắt đầu tải dữ liệu.", 1.2f)
        speaker.speakSetupCue("Đã tải được 50 phần trăm.", 1.5f)
        assertEquals(1, createCalls)
        assertTrue(fake.spoken.isEmpty())

        initCallback?.invoke(TextToSpeech.SUCCESS)
        assertEquals(listOf(Locale.forLanguageTag("vi-VN")), fake.locales)
        // AudioAttributes.Builder() returns null stubs on plain JVM tests without Robolectric.
        val hasRealAudioAttributes = runCatching {
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build()
        }.getOrNull() != null
        if (hasRealAudioAttributes) {
            assertEquals(1, fake.attributes.size)
            assertEquals(AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY, fake.attributes.single().usage)
        }
        assertEquals(listOf(1.5f), fake.rates)
        assertEquals(listOf("Đã tải được 50 phần trăm."), fake.spoken)

        // Post-init cue speaks directly, clamped to speech stops.
        speaker.speakSetupCue("Đã tải xong. Đang kiểm tra dữ liệu.", 1.0f)
        assertEquals(listOf("Đã tải được 50 phần trăm.", "Đã tải xong. Đang kiểm tra dữ liệu."), fake.spoken)

        speaker.stop()
        assertEquals(1, fake.stopCalls)

        // Permanent shutdown once Piper becomes ready blocks any further cues.
        speaker.shutdown()
        assertEquals(2, fake.stopCalls)
        assertEquals(1, fake.shutdownCalls)
        speaker.speakSetupCue("Không được nói sau khi tắt.", 1.0f)
        assertEquals(2, fake.spoken.size)
    }

    @Test
    fun initErrorShutsDownHandleWithoutThrowing() {
        val fake = FakeTtsHandle()
        var initCallback: ((Int) -> Unit)? = null
        val speaker = SystemTtsFallback { onInit ->
            initCallback = onInit
            fake
        }
        speaker.speakSetupCue("Mất kết nối mạng.", 1.0f)
        initCallback?.invoke(TextToSpeech.ERROR)
        assertTrue(fake.spoken.isEmpty())
        assertEquals(1, fake.shutdownCalls)
        assertFalse(fake.locales.isNotEmpty())
    }

    @Test
    fun synchronousOnInitInsideCreateEngineSpeaksLatestCueCleanly() {
        val fake = FakeTtsHandle()
        val speaker = SystemTtsFallback { onInit ->
            onInit(TextToSpeech.SUCCESS)
            fake
        }
        speaker.speakSetupCue("Đang bắt đầu tải dữ liệu.", 1.2f)
        assertEquals(listOf(Locale.forLanguageTag("vi-VN")), fake.locales)
        assertEquals(listOf(1.2f), fake.rates)
        assertEquals(listOf("Đang bắt đầu tải dữ liệu."), fake.spoken)
    }

    @Test
    fun concurrentShutdownDuringCreateEngineClosesCreatedHandleWithoutSpeaking() {
        val fake = FakeTtsHandle()
        lateinit var speaker: SystemTtsFallback
        speaker = SystemTtsFallback { onInit ->
            speaker.shutdown()
            onInit(TextToSpeech.SUCCESS)
            fake
        }
        speaker.speakSetupCue("Đang bắt đầu tải dữ liệu.", 1.0f)
        assertTrue(fake.spoken.isEmpty())
        assertTrue(fake.stopCalls >= 1)
        assertEquals(1, fake.shutdownCalls)
    }

    @Test
    fun unsupportedVietnameseLocaleShutsDownInsteadOfReadingWithEnglishVoice() {
        val previous = Locale.getDefault()
        Locale.setDefault(Locale.US)
        try {
            val fake = FakeTtsHandle(viAvailable = TextToSpeech.LANG_NOT_SUPPORTED)
            val speaker = SystemTtsFallback { onInit ->
                onInit(TextToSpeech.SUCCESS)
                fake
            }
            speaker.speakSetupCue("Đang bắt đầu tải.", 1.0f)
            assertTrue(fake.spoken.isEmpty())
            assertTrue(fake.locales.isEmpty())
            assertEquals(1, fake.shutdownCalls)
        } finally {
            Locale.setDefault(previous)
        }
    }
}
