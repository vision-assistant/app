package com.visionassistant.measurement

import android.graphics.Bitmap
import android.os.SystemClock
import com.visionassistant.application.fixture.JourneyTimeline
import com.visionassistant.application.port.audio.SpeechEngine
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.domain.finder.RotationSample
import com.visionassistant.domain.speech.SttResult
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.PostureSnapshot
import com.visionassistant.domain.vision.VisionGatePolicy
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.MessageDigest
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.json.JSONObject

/** Private test cache only. User-supplied paths never reach Android. */
internal fun checkedFile(folder: File, sha: String, suffix: String, sizes: LongRange): ByteArray {
    require(sha.matches(Regex("[a-f0-9]{64}")))
    val input = File(folder, "$sha.$suffix")
    check(input.canonicalFile == input.absoluteFile && input.isFile && input.length() in sizes)
    return input.readBytes().also { bytes ->
        val actual = MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        check(bytes.size.toLong() in sizes && actual == sha) { "Digest or length mismatch" }
    }
}

/**
 * Injection is at the already rotated RGB boundary, before the real quality gate.
 * This track cannot measure autofocus, YUV conversion, camera motion or microphone latency.
 */
internal class FrameReplay(
    delegate: FrameSource,
    private val folder: File,
    input: JSONObject,
    private val timeline: JourneyTimeline,
) : FrameSource by delegate, AutoCloseable {
    private val w = input.getInt("width").also { require(it in 16..4096) }
    private val h = input.getInt("height").also { require(it in 16..4096 && it*w <= 4_194_304) }
    private val size = w * h * 3L
    private val isFinder = input.getString("route") == "object_finder"
    private val hashes = input.optJSONArray("frame_sha256s")?.let { keys ->
        require(keys.length() in 2..64)
        require(keys.length() * size <= 128L * 1024 * 1024)
        List(keys.length()) { keys.getString(it) }.also {
            require(it.first() == input.getString("rgb_sha256"))
        }
    } ?: listOf(input.getString("rgb_sha256"))
    private var bytes = readFrame(0)
    @Volatile private var previewStep = 0L
    private var sequence = 0L
    val delivered: Long @Synchronized get() = sequence
    private fun readFrame(index: Int) = checkedFile(folder, hashes[index], "rgb", size..size)
    override val hasRearCamera = true
    override val torchState = MutableStateFlow(CameraLight.UNAVAILABLE)
    override val dimPreview = emptyFlow<Boolean>()
    override suspend fun setTorch(enabled: Boolean) = false
    override fun turnOffTorch() = Unit
    override fun release() = Unit
    override fun finderRotation() = emptyFlow<RotationSample>()
    override fun samplePosture(policy: VisionGatePolicy) = PostureSnapshot(0f, 0f, true, true)

    private fun bitmap(): Bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888).also { bitmap ->
        val row = IntArray(w)
        var cursor = 0
        for (y in 0 until h) {
            for (x in 0 until w) {
                val r = bytes[cursor++].toInt() and 255
                val g = bytes[cursor++].toInt() and 255
                val b = bytes[cursor++].toInt() and 255
                row[x] = (255 shl 24) or (r shl 16) or (g shl 8) or b
            }
            bitmap.setPixels(row, 0, w, 0, y, w, 1)
        }
        row.fill(0)
    }

    private val image = MutableStateFlow(bitmap())
    val preview: StateFlow<Bitmap> = image.asStateFlow()

    @Synchronized fun stepPreviewFrame(index: Int): Boolean {
        if (image.value.isRecycled || index !in hashes.indices) return false
        val next = readFrame(index)
        bytes.fill(0)
        bytes = next
        image.value = bitmap()
        return index < hashes.lastIndex
    }

    suspend fun playApproachPreview(frameDelayMs: Long = 55L) {
        if (hashes.size <= 1) return
        if (isFinder) {
            while (currentCoroutineContext().isActive) {
                val idx = ((previewStep.toInt()).coerceAtLeast(0)) % hashes.size
                withContext(Dispatchers.IO) { stepPreviewFrame(idx) }
                previewStep++
                delay(110L)
            }
        } else {
            for (idx in 0..hashes.lastIndex) {
                withContext(Dispatchers.IO) { stepPreviewFrame(idx) }
                if (idx < hashes.lastIndex) delay(frameDelayMs)
            }
            while (currentCoroutineContext().isActive) {
                // Keep subtle live wrist micro-motion between last 2 steady frames until shutter click
                val steadyStart = (hashes.lastIndex - 1).coerceAtLeast(0)
                for (idx in steadyStart..hashes.lastIndex) {
                    withContext(Dispatchers.IO) { stepPreviewFrame(idx) }
                    delay(120L)
                }
            }
        }
    }

    // Keep only the current RGB. The final frame stays in view for temporal confirmation.
    @Synchronized private fun nextFrame(): FrameBuffer {
        check(!image.value.isRecycled)
        val targetIndex = if (!isFinder && hashes.size > 1) {
            hashes.lastIndex
        } else if (hashes.size > 1) {
            ((previewStep.toInt() - 1).coerceAtLeast(0)) % hashes.size
        } else {
            0
        }
        if (hashes[targetIndex] != hashes[0] || targetIndex == 0) {
            val next = readFrame(targetIndex)
            bytes.fill(0)
            bytes = next
            image.value = bitmap()
        }
        val frame = FrameBuffer(w, h, bytes.copyOf(), SystemClock.elapsedRealtime(), ++sequence)
        timeline.once("rgb_supplied")
        return frame
    }
    override suspend fun captureBestFrame(policy: VisionGatePolicy) = withContext(Dispatchers.IO) { nextFrame() }
    override suspend fun captureWithGate(policy: VisionGatePolicy, strictGlare: Boolean) = captureBestFrame(policy)
    override fun openFrameStream(targetHz: Float) = openPacedStream { (1000f / targetHz).toLong() }
    override fun openPacedStream(intervalMs: () -> Long) = flow {
        while (currentCoroutineContext().isActive) {
            val frame = withContext(Dispatchers.IO) { nextFrame() }
            try { emit(frame) } finally { frame.closeZeroFill() }
            delay(intervalMs().coerceAtLeast(1))
        }
    }
    @Synchronized override fun close() {
        bytes.fill(0)
        image.value.recycle()
    }
}

internal class MicrophoneReplay(
    private val speech: SpeechEngine,
    private val folder: File,
    input: JSONObject,
    private val timeline: JourneyTimeline,
) : SpeechEngine by speech, AutoCloseable {
    private val bytes = checkedFile(folder, input.getString("pcm_sha256"), "pcm", 2L..(16_000 * 2 * 15L))
        .also { require(it.size % 2 == 0) }
    override val hasMicrophone = true
    override fun armVoiceInput(hapticEnabled: Boolean) = Unit
    override fun finishInput() = Unit
    override suspend fun transcribeUtterance(maxDurationMs: Long, shouldContinue: () -> Boolean): SttResult {
        require(bytes.size <= 32L * maxDurationMs) { "Input exceeds the app recording limit" }
        val source = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        val waveform = FloatArray(bytes.size / 2) { source.short / 32768f }
        return try {
            if (!shouldContinue()) throw CancellationException("Recording cancelled")
            timeline.once("pcm_supplied")
            val result = speech.transcribePcm16k(waveform)
            timeline.once("stt_completed")
            result
        } finally { waveform.fill(0f) }
    }
    override fun close() = bytes.fill(0)
}
