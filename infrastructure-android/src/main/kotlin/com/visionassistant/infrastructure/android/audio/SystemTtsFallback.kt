package com.visionassistant.infrastructure.android.audio

import android.content.Context
import android.media.AudioAttributes
import android.os.Bundle
import android.speech.tts.TextToSpeech
import android.view.accessibility.AccessibilityManager
import com.visionassistant.application.port.audio.SetupCueSpeaker
import com.visionassistant.domain.task.AppPreferences
import java.util.Locale
import java.util.concurrent.atomic.AtomicInteger

internal interface SystemTtsHandle {
    fun isLanguageAvailable(locale: Locale): Int
    fun setLanguage(locale: Locale): Int
    fun setAudioAttributes(attributes: AudioAttributes)
    fun setSpeechRate(rate: Float)
    fun speakFlush(text: String, utteranceId: String)
    fun stop()
    fun shutdown()
}

private class AndroidSystemTtsHandle(private val tts: TextToSpeech) : SystemTtsHandle {
    override fun isLanguageAvailable(locale: Locale): Int = tts.isLanguageAvailable(locale)
    override fun setLanguage(locale: Locale): Int = tts.setLanguage(locale)
    override fun setAudioAttributes(attributes: AudioAttributes) {
        tts.setAudioAttributes(attributes)
    }
    override fun setSpeechRate(rate: Float) {
        tts.setSpeechRate(rate)
    }
    override fun speakFlush(text: String, utteranceId: String) {
        tts.speak(text, TextToSpeech.QUEUE_FLUSH, Bundle.EMPTY, utteranceId)
    }
    override fun stop() {
        tts.stop()
    }
    override fun shutdown() {
        tts.shutdown()
    }
}

/**
 * Fallback Vietnamese speaker powered by Android's built-in [TextToSpeech] strictly for `Page.SETUP`
 * before Piper's models are downloaded. Lazily created on first setup cue and shut down permanently
 * as soon as Piper becomes ready.
 */
internal class SystemTtsFallback internal constructor(
    private val createEngine: (onInit: (Int) -> Unit) -> SystemTtsHandle?,
    private val isAccessibilityActive: () -> Boolean,
) : SetupCueSpeaker {
    internal constructor(createEngine: (onInit: (Int) -> Unit) -> SystemTtsHandle?) : this(createEngine, { false })

    constructor(context: Context) : this(
        createEngine = { onInit ->
            val appContext = context.applicationContext
            try {
                AndroidSystemTtsHandle(TextToSpeech(appContext) { status -> onInit(status) })
            } catch (_: Exception) {
                null
            }
        },
        isAccessibilityActive = {
            context.applicationContext.getSystemService(AccessibilityManager::class.java)?.isTouchExplorationEnabled == true
        },
    )

    private val lock = Any()
    private val utteranceSeq = AtomicInteger(0)
    private var handle: SystemTtsHandle? = null
    private var initStarted = false
    private var ready = false
    private var permanentlyClosed = false
    private var pendingCue: Pair<String, Float>? = null
    private var pendingInitStatus: Int? = null

    override fun speakSetupCue(textVi: String, speedScale: Float) {
        val clean = textVi.trim()
        if (clean.isEmpty()) return
        val speed = AppPreferences.speechStop(speedScale)
        var toSpeakNow: SystemTtsHandle? = null
        var shouldCreate = false
        synchronized(lock) {
            if (permanentlyClosed) return
            if (ready && handle != null) {
                toSpeakNow = handle
            } else {
                // Keep only the latest setup cue while TextToSpeech is initializing.
                pendingCue = clean to speed
                if (!initStarted) {
                    initStarted = true
                    shouldCreate = true
                }
            }
        }
        if (shouldCreate) {
            val created = createEngine(::onInitialized)
            var shouldShutdownCreated = false
            var syncInitStatus: Int? = null
            synchronized(lock) {
                if (created == null) {
                    pendingCue = null
                    pendingInitStatus = null
                    permanentlyClosed = true
                } else if (permanentlyClosed) {
                    shouldShutdownCreated = true
                } else {
                    handle = created
                    syncInitStatus = pendingInitStatus
                    pendingInitStatus = null
                }
            }
            if (shouldShutdownCreated) {
                runCatching {
                    created?.stop()
                    created?.shutdown()
                }
                return
            }
            if (syncInitStatus != null) {
                applyInitializedStatus(syncInitStatus)
            }
        }
        toSpeakNow?.let { engine ->
            runCatching {
                engine.setSpeechRate(speed)
                engine.speakFlush(clean, "setup-${utteranceSeq.incrementAndGet()}")
            }
        }
    }

    private fun onInitialized(status: Int) {
        synchronized(lock) {
            if (permanentlyClosed) return
            if (handle == null) {
                // Synchronous onInit callback before createEngine returned; handle once assigned.
                pendingInitStatus = status
                return
            }
        }
        applyInitializedStatus(status)
    }

    private fun applyInitializedStatus(status: Int) {
        var engineToShutdown: SystemTtsHandle? = null
        val current = synchronized(lock) {
            val active = handle
            if (permanentlyClosed || active == null) return
            if (status != TextToSpeech.SUCCESS) {
                ready = false
                pendingCue = null
                handle = null
                engineToShutdown = active
                null
            } else {
                active
            }
        }
        engineToShutdown?.let {
            runCatching { it.shutdown() }
            return
        }
        if (current == null) return

        val viLocale = Locale.forLanguageTag("vi-VN")
        val viShortLocale = Locale.forLanguageTag("vi")
        val chosenLocale = runCatching {
            when {
                current.isLanguageAvailable(viLocale) >= TextToSpeech.LANG_AVAILABLE -> viLocale
                current.isLanguageAvailable(viShortLocale) >= TextToSpeech.LANG_AVAILABLE -> viShortLocale
                Locale.getDefault().language == "vi" -> Locale.getDefault()
                else -> null
            }
        }.getOrNull()
        if (chosenLocale == null) {
            synchronized(lock) {
                if (handle === current) {
                    ready = false
                    pendingCue = null
                    handle = null
                    permanentlyClosed = true
                }
            }
            runCatching { current.shutdown() }
            return
        }
        runCatching { current.setLanguage(chosenLocale) }
        runCatching {
            current.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(
                        if (isAccessibilityActive()) AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
                        else AudioAttributes.USAGE_MEDIA
                    )
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
            )
        }

        var engineToSpeak: SystemTtsHandle? = null
        var queued: Pair<String, Float>? = null
        synchronized(lock) {
            if (permanentlyClosed || handle !== current) return
            ready = true
            queued = pendingCue
            pendingCue = null
            if (queued != null) engineToSpeak = current
        }
        val engine = engineToSpeak
        val pair = queued
        if (engine != null && pair != null) {
            val (text, speed) = pair
            runCatching {
                engine.setSpeechRate(speed)
                engine.speakFlush(text, "setup-${utteranceSeq.incrementAndGet()}")
            }
        }
    }

    override fun stop() {
        val current = synchronized(lock) {
            pendingCue = null
            if (ready) handle else null
        }
        current?.let { runCatching { it.stop() } }
    }

    override fun shutdown() {
        val toClose = synchronized(lock) {
            permanentlyClosed = true
            ready = false
            pendingCue = null
            pendingInitStatus = null
            handle.also { handle = null }
        }
        toClose?.let {
            runCatching {
                it.stop()
                it.shutdown()
            }
        }
    }
}
