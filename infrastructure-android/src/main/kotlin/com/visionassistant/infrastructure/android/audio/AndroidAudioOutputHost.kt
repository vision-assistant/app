package com.visionassistant.infrastructure.android.audio

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioTrack
import android.os.Build
import android.os.SystemClock
import android.view.accessibility.AccessibilityManager
import androidx.core.content.ContextCompat
import com.visionassistant.infrastructure.android.audio.SpeechTiming.RATE

internal interface AudioFocusToken

internal interface PlaybackTrack {
    val isInitialized: Boolean
    val configuredSpeed: Float
    val playbackHeadPosition: Long
    val startThresholdFrames: Int
    fun play()
    fun setVolume(gain: Float) = Unit
    fun writeNonBlocking(pcm: ShortArray, offset: Int, count: Int): Int
    fun pauseAndFlush()
    fun release()
}

internal interface AudioOutputHost {
    fun isOutputMuted(): Boolean
    fun minBufferBytes(): Int
    fun requestTransientFocus(onFocusChange: (Int) -> Unit): AudioFocusToken?
    fun abandonFocus(token: AudioFocusToken)
    fun registerBecomingNoisy(onNoisy: () -> Unit): AutoCloseable
    fun createTrack(bufferBytes: Int, speed: Float): PlaybackTrack?
    fun elapsedMs(): Long
}

private class AndroidAudioFocusToken(val request: AudioFocusRequest) : AudioFocusToken

private class AndroidPlaybackTrack(
    private val track: AudioTrack,
    override val configuredSpeed: Float,
) : PlaybackTrack {
    override val isInitialized: Boolean get() = track.state == AudioTrack.STATE_INITIALIZED
    override val playbackHeadPosition: Long get() = track.playbackHeadPosition.toUInt().toLong()
    override val startThresholdFrames: Int
        get() = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            minOf(track.bufferSizeInFrames, track.startThresholdInFrames)
        } else track.bufferSizeInFrames

    override fun play() = track.play()
    override fun setVolume(gain: Float) {
        runCatching { track.setVolume(gain) }
    }
    override fun writeNonBlocking(pcm: ShortArray, offset: Int, count: Int): Int =
        track.write(pcm, offset, count, AudioTrack.WRITE_NON_BLOCKING)
    override fun pauseAndFlush() {
        runCatching { track.pause(); track.flush() }
    }
    override fun release() = track.release()
}

internal fun isPlaybackStreamMuted(
    sdkInt: Int,
    accessibilityActive: Boolean = true,
    accessibilityMaxVolume: Int,
    accessibilityVolume: Int,
    accessibilityMuted: Boolean,
    musicVolume: Int,
    musicMuted: Boolean,
): Boolean = if (accessibilityActive && sdkInt >= Build.VERSION_CODES.O && accessibilityMaxVolume > 0) {
    accessibilityVolume == 0 || accessibilityMuted
} else {
    musicVolume == 0 || musicMuted
}

internal class AndroidAudioOutputHost(context: Context) : AudioOutputHost {
    private val appContext = context.applicationContext
    private val manager = appContext.getSystemService(AudioManager::class.java)
    private val accessibility = appContext.getSystemService(AccessibilityManager::class.java)

    private fun isAccessibilityActive(): Boolean = accessibility?.isTouchExplorationEnabled == true

    private fun audioAttributes(): AudioAttributes = AudioAttributes.Builder()
        .setUsage(
            if (isAccessibilityActive()) AudioAttributes.USAGE_ASSISTANCE_ACCESSIBILITY
            else AudioAttributes.USAGE_MEDIA
        )
        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
        .build()

    override fun isOutputMuted(): Boolean {
        val audio = manager ?: return false
        val a11yActive = isAccessibilityActive()
        val a11yMax = audio.getStreamMaxVolume(AudioManager.STREAM_ACCESSIBILITY)
        val a11yVol = if (a11yMax > 0) audio.getStreamVolume(AudioManager.STREAM_ACCESSIBILITY) else 0
        val a11yMuted = if (a11yMax > 0) audio.isStreamMute(AudioManager.STREAM_ACCESSIBILITY) else false
        return isPlaybackStreamMuted(
            sdkInt = Build.VERSION.SDK_INT,
            accessibilityActive = a11yActive,
            accessibilityMaxVolume = a11yMax,
            accessibilityVolume = a11yVol,
            accessibilityMuted = a11yMuted,
            musicVolume = audio.getStreamVolume(AudioManager.STREAM_MUSIC),
            musicMuted = audio.isStreamMute(AudioManager.STREAM_MUSIC),
        )
    }

    override fun minBufferBytes(): Int =
        AudioTrack.getMinBufferSize(RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)

    override fun requestTransientFocus(onFocusChange: (Int) -> Unit): AudioFocusToken? {
        val audio = manager ?: return null
        val request = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK)
            .setAudioAttributes(audioAttributes())
            .setWillPauseWhenDucked(true)
            .setOnAudioFocusChangeListener(onFocusChange)
            .build()
        return if (audio.requestAudioFocus(request) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED) {
            AndroidAudioFocusToken(request)
        } else null
    }

    override fun abandonFocus(token: AudioFocusToken) {
        val audio = manager ?: return
        val androidToken = token as? AndroidAudioFocusToken ?: return
        audio.abandonAudioFocusRequest(androidToken.request)
    }

    override fun registerBecomingNoisy(onNoisy: () -> Unit): AutoCloseable {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                if (intent?.action == AudioManager.ACTION_AUDIO_BECOMING_NOISY) {
                    onNoisy()
                }
            }
        }
        val filter = IntentFilter(AudioManager.ACTION_AUDIO_BECOMING_NOISY)
        ContextCompat.registerReceiver(appContext, receiver, filter, ContextCompat.RECEIVER_NOT_EXPORTED)
        return AutoCloseable { runCatching { appContext.unregisterReceiver(receiver) } }
    }

    override fun createTrack(bufferBytes: Int, speed: Float): PlaybackTrack? = runCatching {
        val track = AudioTrack.Builder()
            .setAudioAttributes(audioAttributes())
            .setAudioFormat(
                AudioFormat.Builder().setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(RATE).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
            )
            .setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(bufferBytes)
            .build()
        AndroidPlaybackTrack(track, 1f)
    }.getOrNull()

    override fun elapsedMs(): Long = SystemClock.elapsedRealtime()
}

