package com.visionassistant.measurement

import android.os.SystemClock
import com.visionassistant.application.api.FirstUse
import com.visionassistant.application.port.audio.HapticFeedback
import com.visionassistant.application.port.audio.SetupCueSpeaker
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.domain.speech.HapticAudioPolicy
import com.visionassistant.domain.speech.HapticSignal
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.speech.SttStatus
import com.visionassistant.domain.speech.VietnameseNormalizer
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import org.json.JSONArray
import org.json.JSONObject

/**
 * Records sub-millisecond `SystemClock.elapsedRealtimeNanos()` audio events (`user_voice` 16 kHz,
 * `tts` 22,050 Hz Piper V4 including `DM-00` setup progress & boot tips, and `earcon_*` 16 kHz)
 * plus exact `DM-00..DM-28` chapter timestamps (`chapters_ledger.json`) for 0.00 ms drift muxing
 * and standalone 29-chapter slicing.
 */
internal class DemoTimelineLedger(private val outDir: File) {
    private val seq = AtomicInteger(0)
    private val audioEvents = JSONArray()
    private val chapters = JSONArray()
    private val lock = Any()
    private val hapticPolicy = HapticAudioPolicy()
    @Volatile var lastSpeechEndNs = 0L
        private set

    init {
        outDir.mkdirs()
        outDir.listFiles()?.forEach { it.delete() }
    }

    fun recordPcm(
        kind: String,
        sampleRateHz: Int,
        pcm: ShortArray,
        startNs: Long,
        endNs: Long,
        meta: String = "",
    ) {
        if (pcm.isEmpty()) return
        val id = seq.incrementAndGet()
        val fileName = "evt_%04d_%s_%d.pcm".format(id, kind, sampleRateHz)
        val bytes = ByteArray(pcm.size * 2)
        ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asShortBuffer().put(pcm)
        FileOutputStream(File(outDir, fileName)).use { it.write(bytes) }
        synchronized(lock) {
            if (kind == "tts") lastSpeechEndNs = maxOf(lastSpeechEndNs, endNs)
            audioEvents.put(
                JSONObject()
                    .put("id", id)
                    .put("kind", kind)
                    .put("sr", sampleRateHz)
                    .put("samples", pcm.size)
                    .put("start_ns", startNs)
                    .put("end_ns", endNs)
                    .put("file", fileName)
                    .put("meta", meta),
            )
        }
    }

    fun recordChapter(
        code: String,
        slug: String,
        titleVi: String,
        groupVi: String,
        startNs: Long,
        endNs: Long,
        summary: String = "",
    ) {
        synchronized(lock) {
            chapters.put(
                JSONObject()
                    .put("code", code)
                    .put("slug", slug)
                    .put("title_vi", titleVi)
                    .put("group_vi", groupVi)
                    .put("chapter_start_ns", startNs)
                    .put("chapter_end_ns", endNs)
                    .put("duration_sec", (endNs - startNs) / 1_000_000_000.0)
                    .put("summary", summary),
            )
        }
    }

    fun synthesizeEarcon(signal: HapticSignal): ShortArray? {
        val segments = hapticPolicy.pattern(signal).tones
        if (segments.isEmpty()) return null
        val sr = hapticPolicy.earconSampleRateHz
        fun samples(ms: Int) = (ms * sr) / 1_000
        val out = ShortArray(segments.sumOf { samples(it.durationMs).coerceAtLeast(1) + samples(it.gapAfterMs) })
        var cursor = 0
        for (seg in segments) {
            val n = samples(seg.durationMs).coerceAtLeast(1)
            val fadeSamples = (n / hapticPolicy.earconFadeMinDivisor.coerceAtLeast(1)).coerceAtLeast(1)
            val omega = 2.0 * PI * seg.freqHz / sr.toDouble()
            for (i in 0 until n) {
                val env = when {
                    i < fadeSamples -> 0.5 * (1.0 - cos(PI * i / fadeSamples.toDouble()))
                    i >= n - fadeSamples -> 0.5 * (1.0 - cos(PI * (n - 1 - i) / fadeSamples.toDouble()))
                    else -> 1.0
                }
                val sample = sin(omega * i) * seg.amplitude * env * Short.MAX_VALUE
                out[cursor++] = sample.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
            }
            cursor += samples(seg.gapAfterMs)
        }
        return out
    }

    fun saveLedgers(sessionStartNs: Long, sessionEndNs: Long, syncSlateOnNs: Long = 0L, syncSlateOffNs: Long = 0L) {
        val audioRoot = JSONObject()
            .put("session_start_ns", sessionStartNs)
            .put("session_end_ns", sessionEndNs)
            .put("sync_slate_on_ns", syncSlateOnNs)
            .put("sync_slate_off_ns", syncSlateOffNs)
            .put("events", synchronized(lock) { JSONArray(audioEvents.toString()) })
        File(outDir, "audio_ledger.json").writeText(audioRoot.toString(2))

        val chaptersRoot = JSONObject()
            .put("session_start_ns", sessionStartNs)
            .put("session_end_ns", sessionEndNs)
            .put("sync_slate_on_ns", syncSlateOnNs)
            .put("sync_slate_off_ns", syncSlateOffNs)
            .put("chapters", synchronized(lock) { JSONArray(chapters.toString()) })
        File(outDir, "chapters_ledger.json").writeText(chaptersRoot.toString(2))
    }
}

/**
 * Dual-track `SpeechEngine` wrapper:
 * 1. Taps every real `Piper V4` TTS clause (`22,050 Hz` PCM) into `DemoTimelineLedger` (`kind="tts"`).
 * 2. When a scenario queues a Vietnamese regional `.wav` (`16,000 Hz` mono 16-bit PCM) and taps the real UI
 *    **"Nói"** button (or Volume shortcut), plays the `.wav` duration in real time (`delay(wavDurationMs)`)
 *    while the UI Mic/Listening animation is visibly active on screen, logs the exact `start_ns..end_ns`
 *    into `DemoTimelineLedger` (`kind="user_voice"`, `sr=16000`), and runs real `Moonshine-VI` on S25 HTP
 *    via `delegate.transcribePcm16k(floatSamples)`!
 */
// A remote sink may report drain before the last PCM sample at normal speed.
// Hold the caller (including the next clause) to elapsed real time in that case.
private suspend fun awaitPcmEnd(startNs: Long, samples: Int, sampleRate: Int): Long {
    val end = startNs + samples.toLong() * 1_000_000_000L / sampleRate
    val remaining = end - SystemClock.elapsedRealtimeNanos()
    if (remaining > 0L) delay((remaining + 999_999L) / 1_000_000L)
    return SystemClock.elapsedRealtimeNanos()
}

internal class DualTrackShowcaseSpeechEngine(
    private val delegate: SpeechEngine,
    private val wavsDir: File,
    private val ledger: DemoTimelineLedger,
) : SpeechEngine by delegate {

    private val activePlaybacks = AtomicInteger(0)
    val playingPcm: Boolean get() = activePlaybacks.get() > 0

    private data class QueuedUtterance(
        val wavFile: File,
    )

    private val nextUtterance = AtomicReference<QueuedUtterance?>(null)
    @Volatile private var finishRequested = false

    override val hasMicrophone: Boolean = true

    fun queueUserVoiceWav(wavNameOrStem: String) {
        val wavFile = resolveWavFile(wavNameOrStem)
        nextUtterance.set(QueuedUtterance(wavFile))
    }

    override fun armVoiceInput(hapticEnabled: Boolean) {
        finishRequested = false
    }

    override fun finishInput() {
        finishRequested = true
    }

    override suspend fun playPreparedPcm(
        pcmSamples: ShortArray,
        speedScale: Float,
        shouldContinue: () -> Boolean,
    ): Boolean {
        if (pcmSamples.isEmpty() || !shouldContinue()) return false
        val copy = pcmSamples.copyOf()
        val callStartNs = SystemClock.elapsedRealtimeNanos()
        val ok: Boolean
        val endNs: Long
        activePlaybacks.incrementAndGet()
        try {
            // The file is the output device for this recording. Keep the real Piper
            // waveform and respect cancellation even when the test device has no audio route.
            val target = callStartNs + copy.size.toLong() * 1_000_000_000L / 22_050
            while (shouldContinue()) {
                val left = target - SystemClock.elapsedRealtimeNanos()
                if (left <= 0L) break
                delay(minOf(30L, (left + 999_999L) / 1_000_000L))
            }
            endNs = SystemClock.elapsedRealtimeNanos()
            ok = endNs >= target && shouldContinue()
        } finally {
            activePlaybacks.decrementAndGet()
        }
        val pcmDurationNs = (copy.size.toLong() * 1_000_000_000L) / 22_050L
        val playedSamples = if (ok) {
            copy.size
        } else {
            val maxPlayed = (((endNs - callStartNs).coerceAtLeast(0L) * 22_050L) / 1_000_000_000L).toInt()
            maxPlayed.coerceIn(0, copy.size)
        }
        if (playedSamples > 220) {
            // Anchor the waveform to the monotonic presentation clock.
            val trueStartNs = if (ok) maxOf(callStartNs, endNs - pcmDurationNs) else callStartNs
            ledger.recordPcm("tts", 22_050, copy.copyOf(playedSamples), trueStartNs, endNs)
        }
        return ok
    }

    override suspend fun speakClause(
        clauseVi: String,
        speedScale: Float,
        shouldContinue: () -> Boolean,
    ): Boolean {
        val pcm = delegate.synthesizeClausePcm(clauseVi, speedScale, shouldContinue) ?: return false
        return try {
            playPreparedPcm(pcm, 1f, shouldContinue)
        } finally {
            pcm.fill(0)
        }
    }

    override suspend fun transcribeUtterance(
        maxDurationMs: Long,
        shouldContinue: () -> Boolean,
    ): SttResult = transcribeUtterance(maxDurationMs, shouldContinue, 450) {}

    override suspend fun transcribeUtterance(
        maxDurationMs: Long,
        shouldContinue: () -> Boolean,
        hangoverMs: Int,
        onSpeechCaptured: () -> Unit,
    ): SttResult {
        val queued = checkNotNull(nextUtterance.getAndSet(null)) {
            "No user .wav queued before Action.Record / 'Nói' tap!"
        }
        val pcm16 = decode16kMonoWavOrPcm(queued.wavFile)
        check(pcm16.isNotEmpty()) { "Decoded 0 samples from ${queued.wavFile.absolutePath}" }
        val durationMs = ((pcm16.size * 1_000L) / 16_000L).coerceIn(350L, maxDurationMs)

        // Record user voice waveform onto the exact digital audio timeline while the UI visibly
        // stays in Listening state for the real human utterance duration!
        val startNs = SystemClock.elapsedRealtimeNanos()
        var elapsedMs = 0L
        val stepMs = 40L
        while (elapsedMs < durationMs && shouldContinue() && !finishRequested) {
            val sleep = minOf(stepMs, durationMs - elapsedMs)
            delay(sleep)
            elapsedMs += sleep
        }
        if (!shouldContinue()) throw CancellationException("Voice input cancelled")

        val actualSamples = if (finishRequested && elapsedMs < durationMs) {
            ((elapsedMs * 16_000L) / 1_000L).toInt().coerceIn(1, pcm16.size)
        } else {
            pcm16.size
        }
        ledger.recordPcm(
            kind = "user_voice",
            sampleRateHz = 16_000,
            pcm = pcm16.copyOf(actualSamples),
            startNs = startNs,
            endNs = startNs + (actualSamples * 1_000_000_000L) / 16_000L,
            meta = queued.wavFile.name,
        )

        // Brief hangover settle matching PauseDetector before Moonshine-VI NPU transcription
        delay(minOf(hangoverMs.toLong(), 240L).coerceAtLeast(80L))
        if (!shouldContinue()) return SttResult(SttStatus.CANCELLED)

        val floatWave = FloatArray(actualSamples) { i -> pcm16[i] / 32768f }
        return try {
            onSpeechCaptured()
            delegate.transcribePcm16k(floatWave)
        } finally {
            floatWave.fill(0f)
        }
    }

    private fun resolveWavFile(nameOrStem: String): File {
        val exact = when {
            nameOrStem.endsWith(".wav", ignoreCase = true) || nameOrStem.endsWith(".pcm", ignoreCase = true) ->
                File(wavsDir, nameOrStem)
            else -> File(wavsDir, "$nameOrStem.wav")
        }
        if (exact.isFile) return exact
        val prefix = nameOrStem.removeSuffix(".wav").removeSuffix(".pcm").lowercase()
        val match = wavsDir.listFiles()?.firstOrNull { f ->
            f.isFile && (f.name.endsWith(".wav", ignoreCase = true) || f.name.endsWith(".pcm", ignoreCase = true)) &&
                (f.nameWithoutExtension.equals(prefix, ignoreCase = true) ||
                    f.name.lowercase().startsWith(prefix))
        }
        checkNotNull(match) { "Missing user voice WAV '$nameOrStem' in ${wavsDir.absolutePath}" }
        return match
    }

    private fun decode16kMonoWavOrPcm(file: File): ShortArray {
        val bytes = file.readBytes()
        if (file.name.endsWith(".pcm", ignoreCase = true)) {
            val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
            return ShortArray(bytes.size / 2) { buf.short }
        }
        check(bytes.size >= 44 && String(bytes, 0, 4, Charsets.US_ASCII) == "RIFF" &&
            String(bytes, 8, 4, Charsets.US_ASCII) == "WAVE") {
            "Invalid WAV header in ${file.name}"
        }
        val buf = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        var offset = 12
        var channels = 1
        var sampleRate = 16_000
        var bitsPerSample = 16
        while (offset <= bytes.size - 8) {
            val tag = String(bytes, offset, 4, Charsets.US_ASCII)
            val chunkSize = buf.getInt(offset + 4)
            val dataStart = offset + 8
            if (chunkSize < 0 || dataStart + chunkSize > bytes.size) break
            if (tag == "fmt " && chunkSize >= 16) {
                val audioFmt = buf.getShort(dataStart).toInt()
                channels = buf.getShort(dataStart + 2).toInt()
                sampleRate = buf.getInt(dataStart + 4)
                bitsPerSample = buf.getShort(dataStart + 14).toInt()
                check(audioFmt == 1 && bitsPerSample == 16) {
                    "Expected 16-bit PCM WAV in ${file.name}, got fmt=$audioFmt bits=$bitsPerSample"
                }
            } else if (tag == "data") {
                val frames = chunkSize / (2 * channels.coerceAtLeast(1))
                buf.position(dataStart)
                val mono = ShortArray(frames) {
                    var sum = 0
                    for (c in 0 until channels) sum += buf.short.toInt()
                    (sum / channels).coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
                }
                return if (sampleRate == 16_000) mono else resampleMono(mono, sampleRate, 16_000)
            }
            offset = dataStart + chunkSize + (chunkSize and 1)
        }
        error("No data chunk found in ${file.name}")
    }

    private fun resampleMono(src: ShortArray, srcSr: Int, dstSr: Int): ShortArray {
        if (src.isEmpty() || srcSr == dstSr) return src
        val dstLen = ((src.size.toLong() * dstSr) / srcSr).toInt().coerceAtLeast(1)
        return ShortArray(dstLen) { i ->
            val pos = i.toDouble() * (srcSr.toDouble() / dstSr.toDouble())
            val i0 = pos.toInt().coerceIn(0, src.lastIndex)
            val i1 = (i0 + 1).coerceIn(0, src.lastIndex)
            val frac = pos - i0
            val v = src[i0] * (1.0 - frac) + src[i1] * frac
            v.toInt().coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt()).toShort()
        }
    }
}

/**
 * Captures pre-Piper `Page.SETUP` cold-start download milestone announcements and `FirstUse.bootTips`
 * directly onto `DemoTimelineLedger` (`kind="tts"`, `22,050 Hz`) during `DM-00`, using a separate
 * mirror-backed `DataGraph` (`mirrorSpeechEngine`) so headless AOSP test devices (which lack Vietnamese
 * System TTS) speak crystal-clear `Piper V4` Vietnamese audio even while the cold-start app's own
 * `noBackupFilesDir/models` is still downloading!
 */
internal class LedgerSetupCueSpeaker(
    private val scope: CoroutineScope,
    private val mirrorSpeechEngine: SpeechEngine,
    private val ledger: DemoTimelineLedger,
    private val delegate: SetupCueSpeaker,
) : SetupCueSpeaker {

    private val bootTipsSet = FirstUse.bootTips.toSet()
    private val completedTipsCount = AtomicInteger(0)

    val spokenBootTipCount: Int get() = completedTipsCount.get()

    @Volatile private var activeJob: Job? = null
    @Volatile var isSpeakingCue: Boolean = false
        private set

    override fun speakSetupCue(textVi: String, speedScale: Float) {
        delegate.speakSetupCue(textVi, speedScale)
        if (textVi.isBlank()) return
        val isBootTip = textVi.trim() in bootTipsSet
        val previous = activeJob
        activeJob = scope.launch(Dispatchers.IO) {
            previous?.join()
            isSpeakingCue = true
            try {
                val phrases = VietnameseNormalizer.prepareSpeech(textVi)
                var completedAllPhrases = phrases.isNotEmpty()
                for (phrase in phrases) {
                    if (!isActive) {
                        completedAllPhrases = false
                        break
                    }
                    val pcm = mirrorSpeechEngine.synthesizeClausePcm(
                        phrase.piperInput,
                        speedScale,
                    ) { isActive }
                    if (pcm == null || pcm.isEmpty() || !isActive) {
                        pcm?.fill(0)
                        completedAllPhrases = false
                        continue
                    }
                    try {
                        val copy = pcm.copyOf()
                        val callStartNs = SystemClock.elapsedRealtimeNanos()
                        val endNs = awaitPcmEnd(callStartNs, copy.size, 22_050)
                        ledger.recordPcm(
                            kind = "tts",
                            sampleRateHz = 22_050,
                            pcm = copy,
                            startNs = callStartNs,
                            endNs = endNs,
                            meta = if (isBootTip) "boot_tip:${phrase.text.take(40)}" else "setup_cue:${phrase.text.take(40)}",
                        )
                    } finally {
                        pcm.fill(0)
                    }
                    if (isActive) delay(85L)
                }
                if (isBootTip && completedAllPhrases && isActive) {
                    completedTipsCount.incrementAndGet()
                }
            } finally {
                isSpeakingCue = false
            }
        }
    }

    override fun stop() {
        activeJob?.cancel()
        activeJob = null
        isSpeakingCue = false
        delegate.stop()
    }

    override fun shutdown() {
        stop()
        delegate.shutdown()
    }
}

internal class LedgerTappedHaptics(
    private val delegate: HapticFeedback,
    private val ledger: DemoTimelineLedger,
) : HapticFeedback {
    override fun emit(signal: HapticSignal, enabled: Boolean) {
        if (enabled) {
            val startNs = SystemClock.elapsedRealtimeNanos()
            ledger.synthesizeEarcon(signal)?.let { pcm ->
                val durNs = (pcm.size * 1_000_000_000L) / 16_000L
                ledger.recordPcm(
                    kind = "earcon_${signal.name.lowercase()}",
                    sampleRateHz = 16_000,
                    pcm = pcm,
                    startNs = startNs,
                    endNs = startNs + durNs,
                    meta = signal.name,
                )
            }
        }
        delegate.emit(signal, enabled)
    }

    override suspend fun awaitAudioIdle(maxWaitMs: Long) = delegate.awaitAudioIdle(maxWaitMs)
}
