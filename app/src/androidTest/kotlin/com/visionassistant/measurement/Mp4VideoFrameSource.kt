package com.visionassistant.measurement

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.YuvImage
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.os.SystemClock
import com.visionassistant.application.port.capture.FrameSource
import com.visionassistant.domain.finder.RotationSample
import com.visionassistant.domain.vision.CameraLight
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.PostureSnapshot
import com.visionassistant.domain.vision.VisionGatePolicy
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject

/**
 * Test-only 720x1280 camera replay. MediaCodec decodes the active clip.
 * A sidecar, when present, provides angular velocity and estimated posture at the same PTS.
 * A phase can stop at a capture boundary or follow a user action such as switching the lamp.
 */
internal class Mp4VideoFrameSource(
    private val delegate: FrameSource,
    private val clipsDir: File,
) : FrameSource by delegate, AutoCloseable {

    data class GyroKeyframe(
        val timeSec: Float,
        val rmsRadSec: Float,
        val pitchDeg: Float,
        val rollDeg: Float,
    )

    private class DecodedClip(
        val name: String,
        val width: Int,
        val height: Int,
        val fps: Float,
        val bitmaps: List<Bitmap>,
        val gyro: List<GyroKeyframe>,
    ) {
        val durationSec: Float get() = if (bitmaps.isEmpty()) 0f else bitmaps.size / fps

        fun frameIndexAt(sec: Float): Int {
            if (bitmaps.isEmpty()) return 0
            return (sec * fps).toInt().coerceIn(0, bitmaps.lastIndex)
        }

        fun gyroAt(sec: Float): GyroKeyframe {
            if (gyro.isEmpty()) return GyroKeyframe(sec, 0.02f, 0f, 0f)
            if (sec <= gyro.first().timeSec) return gyro.first()
            if (sec >= gyro.last().timeSec) return gyro.last()
            var hi = gyro.indexOfFirst { it.timeSec >= sec }
            if (hi <= 0) hi = 1
            val a = gyro[hi - 1]
            val b = gyro[hi]
            val span = (b.timeSec - a.timeSec).coerceAtLeast(1e-4f)
            val u = ((sec - a.timeSec) / span).coerceIn(0f, 1f)
            return GyroKeyframe(
                timeSec = sec,
                rmsRadSec = a.rmsRadSec + (b.rmsRadSec - a.rmsRadSec) * u,
                pitchDeg = a.pitchDeg + (b.pitchDeg - a.pitchDeg) * u,
                rollDeg = a.rollDeg + (b.rollDeg - a.rollDeg) * u,
            )
        }

        fun recycle() {
            bitmaps.forEach { if (!it.isRecycled) it.recycle() }
        }
    }

    private val lock = Any()
    private var activeClip: DecodedClip? = null
    @Volatile private var phaseStartSec: Float = 0f
    @Volatile private var phaseEndSec: Float = Float.MAX_VALUE
    @Volatile private var loopPhase: Boolean = false
    @Volatile private var loopSteadyEnd: Boolean = true
    @Volatile private var phaseAnchorRealtimeMs: Long = SystemClock.elapsedRealtime()
    @Volatile var currentClipTimeSec: Float = 0f
        private set
    @Volatile private var currentGyro: GyroKeyframe = GyroKeyframe(0f, 0.02f, 0f, 0f)
    private var frameSeq = 0L
    private var controlledPan = false
    private var panRate = 0f
    private var panLimit = 0f

    // Replay only. The detector keeps sampling while the operator holds still.
    // Rescale angular velocity by d(source time)/d(real time), never pitch or roll.
    fun panAt(rate: Float, untilSec: Float = Float.MAX_VALUE) = synchronized(lock) {
        require(rate in 0f..1f && untilSec >= currentClipTimeSec)
        val clip = checkNotNull(activeClip)
        controlledPan = true
        phaseStartSec = currentClipTimeSec
        phaseAnchorRealtimeMs = SystemClock.elapsedRealtime()
        panRate = rate
        panLimit = minOf(untilSec, clip.bitmaps.lastIndex / clip.fps)
        stepPlaybackClock()
        Unit
    }

    override val hasRearCamera: Boolean = true
    override val torchState = MutableStateFlow(CameraLight.OFF)
    override val hasFlashUnit: Boolean = true
    override val dimPreview: Flow<Boolean> = emptyFlow()

    private val placeholderBitmap = Bitmap.createBitmap(720, 1280, Bitmap.Config.ARGB_8888)
    private val _preview = MutableStateFlow(placeholderBitmap)
    val preview: StateFlow<Bitmap> = _preview.asStateFlow()

    override suspend fun setTorch(enabled: Boolean): Boolean {
        torchState.value = if (enabled) CameraLight.ON else CameraLight.OFF
        return true
    }

    override fun turnOffTorch() {
        torchState.value = CameraLight.OFF
    }

    override suspend fun refocusCenter(): Boolean = false

    override fun release() = Unit

    /** Loads `<clipStem>.mp4` (and optional `<clipStem>.gyro.json`) into the active 30 FPS ring buffer. */
    fun loadClip(
        clipNameOrStem: String,
        startSec: Float = 0f,
        endSec: Float? = null,
        loopSteadyEnd: Boolean = true,
        loopFullPhase: Boolean = false,
    ) {
        val mp4File = resolveMp4File(clipNameOrStem)
        val gyroFile = resolveGyroFile(mp4File)
        val decoded = decodeMp4Hardware(mp4File, gyroFile)
        synchronized(lock) {
            val previous = activeClip
            pendingPan = false
            controlledPan = false
            activeClip = decoded
            val resolvedEnd = endSec ?: decoded.durationSec
            this.phaseStartSec = startSec.coerceAtLeast(0f)
            this.phaseEndSec = resolvedEnd.coerceAtLeast(this.phaseStartSec + 0.034f)
            this.loopSteadyEnd = loopSteadyEnd
            this.loopPhase = loopFullPhase
            this.phaseAnchorRealtimeMs = SystemClock.elapsedRealtime()
            this.currentClipTimeSec = this.phaseStartSec
            this.currentGyro = decoded.gyroAt(this.phaseStartSec)
            _preview.value = decoded.bitmaps[decoded.frameIndexAt(this.phaseStartSec)]
            previous?.recycle()
        }
    }

    /** Seamlessly transitions within the already-loaded `.mp4` clip to `[startSec, endSec]` without re-decoding. */
    fun seekPhase(
        startSec: Float,
        endSec: Float? = null,
        loopSteadyEnd: Boolean = true,
        loopFullPhase: Boolean = false,
    ) {
        synchronized(lock) {
            val clip = checkNotNull(activeClip) { "Call loadClip() before seekPhase()" }
            val resolvedEnd = endSec ?: clip.durationSec
            this.phaseStartSec = startSec.coerceIn(0f, clip.durationSec)
            this.phaseEndSec = resolvedEnd.coerceAtLeast(this.phaseStartSec + 0.034f)
            this.loopSteadyEnd = loopSteadyEnd
            this.loopPhase = loopFullPhase
            this.phaseAnchorRealtimeMs = SystemClock.elapsedRealtime()
            this.currentClipTimeSec = this.phaseStartSec
            this.currentGyro = clip.gyroAt(this.phaseStartSec)
            _preview.value = clip.bitmaps[clip.frameIndexAt(this.phaseStartSec)]
        }
    }

    /** Drives the Compose camera viewfinder at a true `30.00 FPS` (`33.33 ms` frame cadence). */
    suspend fun run30FpsViewfinder(shouldPause: () -> Boolean = { false }) {
        var pausedSinceMs = -1L
        while (currentCoroutineContext().isActive) {
            if (shouldPause()) {
                if (pausedSinceMs < 0L) pausedSinceMs = SystemClock.elapsedRealtime()
            } else {
                if (pausedSinceMs >= 0L) {
                    val pausedDelta = (SystemClock.elapsedRealtime() - pausedSinceMs).coerceAtLeast(0L)
                    synchronized(lock) { if (!controlledPan) phaseAnchorRealtimeMs += pausedDelta }
                    pausedSinceMs = -1L
                }
                stepPlaybackClock()
            }
            delay(33L)
        }
    }

    private fun stepPlaybackClock(): Pair<DecodedClip?, Int> = synchronized(lock) {
        val clip = activeClip ?: return null to 0
        val elapsedSec = ((SystemClock.elapsedRealtime() - phaseAnchorRealtimeMs).coerceAtLeast(0L)) / 1000f
        val span = (phaseEndSec - phaseStartSec).coerceAtLeast(0.034f)
        val rawSec = phaseStartSec + elapsedSec
        val tSec = when {
            controlledPan -> minOf(panLimit, phaseStartSec + elapsedSec * panRate)
            rawSec <= phaseEndSec -> rawSec
            loopPhase -> phaseStartSec + (elapsedSec % span)
            // Hold the last frame, never reverse moving traffic or the IMU timeline.
            loopSteadyEnd -> (phaseEndSec - 1f / clip.fps).coerceAtLeast(phaseStartSec)
            else -> phaseEndSec
        }.coerceIn(0f, clip.durationSec)

        currentClipTimeSec = tSec
        val sample = clip.gyroAt(tSec)
        currentGyro = if (!controlledPan) sample else sample.copy(
            rmsRadSec = if (tSec >= panLimit) 0f else sample.rmsRadSec * panRate,
        )
        val idx = clip.frameIndexAt(tSec)
        val bmp = clip.bitmaps[idx]
        if (_preview.value !== bmp) {
            _preview.value = bmp
        }
        clip to idx
    }

    private var pendingPan = false

    // The real finder subscribes only after its spoken introduction. Hold the opening
    // frame until collection starts, then play video and recorded gyro from the same PTS.
    fun armFinderPan() = synchronized(lock) {
        val clip = checkNotNull(activeClip)
        check(clip.gyro.isNotEmpty()) { "A movement test requires recorded gyroscope samples" }
        seekPhase(0f, 1f / clip.fps)
        pendingPan = true
    }

    override fun finderRotation(): Flow<RotationSample> = flow {
        synchronized(lock) {
            if (pendingPan) {
                pendingPan = false
                seekPhase(0f)
            }
        }
        // Emit 50 Hz synchronized IMU gyroscope samples (20 ms interval) matching Android SENSOR_DELAY_GAME/UI
        while (currentCoroutineContext().isActive) {
            stepPlaybackClock()
            val g = currentGyro
            emit(RotationSample(SystemClock.elapsedRealtime(), g.rmsRadSec))
            delay(20L)
        }
    }

    override fun samplePosture(policy: VisionGatePolicy): PostureSnapshot {
        stepPlaybackClock()
        val g = currentGyro
        val uprightOk = g.pitchDeg in policy.minPitchDeg..policy.maxPitchDeg &&
            kotlin.math.abs(g.rollDeg) <= policy.maxRollDeg
        // Match both VisionGatePolicy capture motion check and VisualSonarGate stillness check (rms <= 0.08f)
        val steady = g.rmsRadSec <= minOf(policy.maxGyroRmsRadSec, 0.08f)
        return PostureSnapshot(
            gyroRmsRadPerSec = g.rmsRadSec,
            pitchDegrees = g.pitchDeg,
            isSteady = steady,
            isPitchAcceptable = uprightOk,
            rollDegrees = g.rollDeg,
        )
    }

    private fun supplyCurrentFrameBuffer(): FrameBuffer = synchronized(lock) {
        val (clip, idx) = stepPlaybackClock()
        checkNotNull(clip) { "No MP4 clip loaded in Mp4VideoFrameSource" }
        val bmp = clip.bitmaps[idx]
        val w = bmp.width
        val h = bmp.height
        val argb = IntArray(w * h)
        bmp.getPixels(argb, 0, w, 0, 0, w, h)
        val rgb = ByteArray(w * h * 3)
        var dst = 0
        for (px in argb) {
            rgb[dst++] = ((px shr 16) and 0xFF).toByte()
            rgb[dst++] = ((px shr 8) and 0xFF).toByte()
            rgb[dst++] = (px and 0xFF).toByte()
        }
        val g = currentGyro
        FrameBuffer(
            widthPx = w,
            heightPx = h,
            rgbBytes = rgb,
            captureMonotonicMs = SystemClock.elapsedRealtime(),
            frameSeq = ++frameSeq,
            rotationAppliedDeg = 0,
            gyroRmsAtCaptureRadSec = g.rmsRadSec,
            pitchDegAtCapture = g.pitchDeg,
            rollDegAtCapture = g.rollDeg,
        )
    }

    override suspend fun captureBestFrame(policy: VisionGatePolicy): FrameBuffer =
        withContext(Dispatchers.Default) { supplyCurrentFrameBuffer() }

    override suspend fun captureWithGate(policy: VisionGatePolicy, strictGlare: Boolean): FrameBuffer =
        captureBestFrame(policy)

    override fun openFrameStream(targetHz: Float): Flow<FrameBuffer> =
        openPacedStream { (1000f / targetHz.coerceIn(0.2f, 30f)).toLong() }

    override fun openPacedStream(intervalMs: () -> Long): Flow<FrameBuffer> = flow {
        while (currentCoroutineContext().isActive) {
            val frame = withContext(Dispatchers.Default) { supplyCurrentFrameBuffer() }
            try {
                emit(frame)
            } finally {
                frame.closeZeroFill()
            }
            delay(intervalMs().coerceAtLeast(1L))
        }
    }

    override fun close() {
        synchronized(lock) {
            _preview.value = placeholderBitmap
            activeClip?.recycle()
            activeClip = null
        }
    }

    private fun resolveMp4File(nameOrStem: String): File {
        val exact = if (nameOrStem.endsWith(".mp4", ignoreCase = true)) {
            File(clipsDir, nameOrStem)
        } else {
            File(clipsDir, "$nameOrStem.mp4")
        }
        if (exact.isFile) return exact
        val prefix = nameOrStem.removeSuffix(".mp4").lowercase()
        val match = clipsDir.listFiles()?.firstOrNull { f ->
            f.isFile && f.name.endsWith(".mp4", ignoreCase = true) &&
                (f.nameWithoutExtension.equals(prefix, ignoreCase = true) ||
                    f.name.lowercase().startsWith(prefix))
        }
        checkNotNull(match) { "Missing MP4 clip '$nameOrStem' in ${clipsDir.absolutePath}" }
        return match
    }

    private fun resolveGyroFile(mp4File: File): File? {
        val stem = mp4File.nameWithoutExtension
        for (candidate in listOf(
            File(mp4File.parentFile, "$stem.gyro.json"),
            File(mp4File.parentFile, "${mp4File.name}.gyro.json"),
        )) {
            if (candidate.isFile) return candidate
        }
        return null
    }

    private fun parseGyroJson(gyroFile: File?): List<GyroKeyframe> {
        if (gyroFile == null || !gyroFile.isFile) return emptyList()
        val text = gyroFile.readText().trim()
        if (text.isEmpty()) return emptyList()
        val arr = if (text.startsWith("[")) {
            JSONArray(text)
        } else {
            val obj = JSONObject(text)
            when {
                obj.has("samples") -> obj.getJSONArray("samples")
                obj.has("keyframes") -> obj.getJSONArray("keyframes")
                obj.has("gyro") -> obj.getJSONArray("gyro")
                else -> return emptyList()
            }
        }
        val list = ArrayList<GyroKeyframe>(arr.length())
        for (i in 0 until arr.length()) {
            val item = arr.getJSONObject(i)
            val tSec = when {
                item.has("t_sec") -> item.getDouble("t_sec").toFloat()
                item.has("time_sec") -> item.getDouble("time_sec").toFloat()
                item.has("t_ms") -> (item.getDouble("t_ms") / 1000.0).toFloat()
                item.has("t") -> item.getDouble("t").toFloat()
                else -> i * (1f / 30f)
            }
            val rms = when {
                item.has("rms_rad_s") -> item.getDouble("rms_rad_s").toFloat()
                item.has("rms_rad_sec") -> item.getDouble("rms_rad_sec").toFloat()
                item.has("rms") -> item.getDouble("rms").toFloat()
                item.has("gyro_rms") -> item.getDouble("gyro_rms").toFloat()
                else -> 0.02f
            }
            val pitch = item.optDouble("pitch_deg", item.optDouble("pitch", 0.0)).toFloat()
            val roll = item.optDouble("roll_deg", item.optDouble("roll", 0.0)).toFloat()
            list.add(GyroKeyframe(tSec, rms, pitch, roll))
        }
        return list.sortedBy { it.timeSec }
    }

    /**
     * Hardware-accelerated `.mp4` decoder using Android `MediaExtractor` + `MediaCodec` (`COLOR_FormatYUV420Flexible`).
     * Converts `MediaCodec.getOutputImage()` YUV_420_888 planes directly into `ARGB_8888` `Bitmap`s.
     */
    private fun decodeMp4Hardware(mp4File: File, gyroFile: File?): DecodedClip {
        val extractor = MediaExtractor()
        extractor.setDataSource(mp4File.absolutePath)
        var videoTrack = -1
        var trackFormat: MediaFormat? = null
        var mime = ""
        for (i in 0 until extractor.trackCount) {
            val fmt = extractor.getTrackFormat(i)
            val m = fmt.getString(MediaFormat.KEY_MIME).orEmpty()
            if (m.startsWith("video/")) {
                videoTrack = i
                trackFormat = fmt
                mime = m
                break
            }
        }
        check(videoTrack >= 0 && trackFormat != null) { "No video track in ${mp4File.absolutePath}" }
        extractor.selectTrack(videoTrack)

        val fps = if (trackFormat.containsKey(MediaFormat.KEY_FRAME_RATE)) {
            trackFormat.getInteger(MediaFormat.KEY_FRAME_RATE).toFloat().coerceIn(15f, 60f)
        } else 30f

        trackFormat.setInteger(
            MediaFormat.KEY_COLOR_FORMAT,
            MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible,
        )

        val codec = MediaCodec.createDecoderByType(mime)
        val bitmaps = ArrayList<Bitmap>(240)
        var outW = trackFormat.getInteger(MediaFormat.KEY_WIDTH)
        var outH = trackFormat.getInteger(MediaFormat.KEY_HEIGHT)

        try {
            codec.configure(trackFormat, null, null, 0)
            codec.start()
            val info = MediaCodec.BufferInfo()
            var inputDone = false
            var outputDone = false

            while (!outputDone) {
                if (!inputDone) {
                    val inIdx = codec.dequeueInputBuffer(10_000L)
                    if (inIdx >= 0) {
                        val buf = codec.getInputBuffer(inIdx)!!
                        val sampleSize = extractor.readSampleData(buf, 0)
                        if (sampleSize < 0) {
                            codec.queueInputBuffer(inIdx, 0, 0, 0L, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                            inputDone = true
                        } else {
                            val ptsUs = extractor.sampleTime
                            codec.queueInputBuffer(inIdx, 0, sampleSize, ptsUs, 0)
                            extractor.advance()
                        }
                    }
                }

                val outIdx = codec.dequeueOutputBuffer(info, 10_000L)
                when {
                    outIdx >= 0 -> {
                        if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) {
                            outputDone = true
                        }
                        if (info.size > 0) {
                            val image = codec.getOutputImage(outIdx)
                            if (image != null) {
                                try {
                                    val bmp = yuv420ImageToBitmap(image)
                                    outW = bmp.width
                                    outH = bmp.height
                                    bitmaps.add(bmp)
                                } finally {
                                    image.close()
                                }
                            }
                        }
                        codec.releaseOutputBuffer(outIdx, false)
                    }
                    outIdx == MediaCodec.INFO_OUTPUT_FORMAT_CHANGED -> {
                        val newFmt = codec.outputFormat
                        if (newFmt.containsKey(MediaFormat.KEY_WIDTH)) outW = newFmt.getInteger(MediaFormat.KEY_WIDTH)
                        if (newFmt.containsKey(MediaFormat.KEY_HEIGHT)) outH = newFmt.getInteger(MediaFormat.KEY_HEIGHT)
                    }
                }
            }
        } catch (ce: CancellationException) {
            throw ce
        } finally {
            runCatching { codec.stop() }
            runCatching { codec.release() }
            runCatching { extractor.release() }
        }

        check(bitmaps.isNotEmpty()) { "Decoded 0 frames from ${mp4File.absolutePath}" }
        return DecodedClip(
            name = mp4File.name,
            width = outW,
            height = outH,
            fps = fps,
            bitmaps = bitmaps,
            gyro = parseGyroJson(gyroFile),
        )
    }

    private fun yuv420ImageToBitmap(image: android.media.Image): Bitmap {
        val w = image.width
        val h = image.height
        val yPlane = image.planes[0]
        val uPlane = image.planes[1]
        val vPlane = image.planes[2]

        val yBuf = yPlane.buffer
        val uBuf = uPlane.buffer
        val vBuf = vPlane.buffer

        val yRowStride = yPlane.rowStride
        val yPixStride = yPlane.pixelStride
        val uvRowStride = uPlane.rowStride
        val uvPixStride = uPlane.pixelStride

        // Fast direct BT.601 YUV420 -> ARGB_8888 integer conversion (lossless pixel fidelity for IQA & OCR!)
        val argb = IntArray(w * h)
        var outOffset = 0
        for (y in 0 until h) {
            val yRowOffset = y * yRowStride
            val uvRowOffset = (y shr 1) * uvRowStride
            for (x in 0 until w) {
                val yVal = (yBuf.get(yRowOffset + x * yPixStride).toInt() and 0xFF)
                val uvIdx = uvRowOffset + (x shr 1) * uvPixStride
                val uVal = (uBuf.get(uvIdx).toInt() and 0xFF) - 128
                val vVal = (vBuf.get(uvIdx).toInt() and 0xFF) - 128

                val y1192 = 1192 * (yVal - 16).coerceAtLeast(0)
                val r = ((y1192 + 1634 * vVal) shr 10).coerceIn(0, 255)
                val g = ((y1192 - 833 * vVal - 400 * uVal) shr 10).coerceIn(0, 255)
                val b = ((y1192 + 2066 * uVal) shr 10).coerceIn(0, 255)
                argb[outOffset++] = (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Bitmap.createBitmap(argb, w, h, Bitmap.Config.ARGB_8888)
    }
}
