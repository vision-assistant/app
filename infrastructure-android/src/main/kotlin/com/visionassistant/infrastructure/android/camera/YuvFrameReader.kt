package com.visionassistant.infrastructure.android.camera

import androidx.camera.core.ImageProxy
import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.VisionGatePolicy
import com.visionassistant.infrastructure.nativeapi.NativePixels
import com.visionassistant.infrastructure.nativeapi.NativeRuntime
import java.nio.ByteBuffer
import java.util.concurrent.atomic.AtomicLong

/** Plane offsets are in bytes. The shared CameraX ViewPort crops the preview and analysis to one field of view. */
internal class YuvFrameReader(private val posture: PostureMonitor, private val policy: VisionGatePolicy) {
    private val sequence = AtomicLong()

    fun read(proxy: ImageProxy, at: Long): FrameBuffer? {
        val planes = proxy.planes
        if (planes.size < 3 || !NativeRuntime.isLoaded) return null
        if (planes[0].pixelStride != 1 || planes[1].rowStride != planes[2].rowStride ||
            planes[1].pixelStride != planes[2].pixelStride) return null
        val crop = proxy.cropRect
        // Move the origin inward at most one pixel and clamp size to even bounds to align 4:2:0 chroma samples.
        val x = (crop.left + 1) and -2
        val y = (crop.top + 1) and -2
        val width = (crop.right - x) and -2
        val height = (crop.bottom - y) and -2
        if (x < 0 || y < 0 || width < 2 || height < 2 ||
            crop.right > proxy.width || crop.bottom > proxy.height) return null
        fun plane(id: Int): ByteBuffer? {
            val p = planes[id]
            val step = if (id == 0) 1 else 2
            val offset = (y / step) * p.rowStride + (x / step) * p.pixelStride
            return window(p.buffer, offset)
        }
        val rotation = proxy.imageInfo.rotationDegrees
        val metrics = FloatArray(6)
        val rgb = NativePixels.convertYuv420AndEvaluateIqaWithPolicy(
            yBuf = plane(0) ?: return null, yRowStride = planes[0].rowStride,
            uBuf = plane(1) ?: return null, uvRowStride = planes[1].rowStride, uvPixelStride = planes[1].pixelStride,
            vBuf = plane(2) ?: return null, srcWidth = width, srcHeight = height, rotationDeg = rotation,
            darkLumaThreshold = policy.minMeanLuma,
            glareLumaThreshold = policy.glareTileLumaThreshold,
            sharpnessPercentile = policy.iqaPercentile,
            tileGlareFractionThreshold = policy.glareTilePixelRatio,
            flatDarkOcclusionSharpMax = policy.flatDarkSharpnessMax,
            flatDarkOcclusionLumaMax = policy.flatDarkLumaMax,
            fingerOcclusionSharpMax = policy.fingerGlowSharpnessMax,
            fingerOcclusionLumaMax = policy.fingerGlowLumaMax,
            fingerOcclusionRedOverGreenMin = policy.fingerGlowRedGreenRatio,
            fingerOcclusionRedOverBlueMin = policy.fingerGlowRedBlueRatio,
            lapStepDivisor = policy.lapStepDivisor,
            outIqa6 = metrics,
        ) ?: return null
        val swap = rotation == 90 || rotation == 270
        val pose = posture.sampleSnapshot(policy, at)
        return FrameBuffer(
            if (swap) height else width, if (swap) width else height, rgb, at, sequence.incrementAndGet(),
            rotation, pose.gyroRmsRadPerSec, pose.pitchDegrees, metrics, pose.rollDegrees,
        )
    }

    companion object {
        fun window(bytes: ByteBuffer, offset: Int): ByteBuffer? {
            if (!bytes.isDirect || offset !in 0 until bytes.remaining()) return null
            val copy = bytes.duplicate()
            copy.position(copy.position() + offset)
            return copy.slice()
        }

        fun timestamp(timestampNs: Long, elapsedNow: Long, sharesClock: Boolean): Long {
            val sensorMs = timestampNs / 1_000_000
            return if (sharesClock && sensorMs in 1L..elapsedNow) sensorMs else elapsedNow
        }
    }
}
