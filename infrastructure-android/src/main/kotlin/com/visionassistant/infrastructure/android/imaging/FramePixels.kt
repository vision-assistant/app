package com.visionassistant.infrastructure.android.imaging

import com.visionassistant.domain.vision.FrameBuffer
import com.visionassistant.domain.vision.RectNorm
import com.visionassistant.domain.vision.VisionGatePolicy
import com.visionassistant.infrastructure.nativeapi.NativePixels
import com.visionassistant.infrastructure.nativeapi.NativeRuntime

/** Pixel operations only. Posture and acquisition decisions stay with the camera. */
internal object FramePixels {
    fun enhanceRgbForTask(rgbBytes: ByteArray, width: Int, height: Int, mode: Int): ByteArray? {
        if (!NativeRuntime.isLoaded || mode == NativePixels.ENHANCE_NONE || width <= 0 || height <= 0) return null
        if (rgbBytes.size < width * height * 3) return null
        return NativePixels.enhanceRgbForTask(rgbBytes, width, height, mode)
    }

    fun prepareVlmRgb512(frame: FrameBuffer): ByteArray {
        if (!frame.isUsable) return ByteArray(0)
        if (NativeRuntime.isLoaded) {
            return NativePixels.prepareVlmRgb512(
                frame.rgbBytes, frame.widthPx, frame.heightPx, NativePixels.ENHANCE_NONE,
            ) ?: ByteArray(0)
        }
        // Only an identity copy can preserve the input contract without the native filter.
        return if (frame.widthPx == 512 && frame.heightPx == 512) frame.rgbBytes.copyOf(512 * 512 * 3)
        else ByteArray(0)
    }

    fun measureIqa(
        frame: FrameBuffer,
        policy: VisionGatePolicy,
        roiNorm: RectNorm? = null,
    ): FloatArray? =
        if (NativeRuntime.isLoaded && frame.isUsable) {
            val x0: Int
            val y0: Int
            val x1: Int
            val y1: Int
            if (roiNorm != null && roiNorm.width > 0f && roiNorm.height > 0f) {
                x0 = (roiNorm.left.coerceIn(0f, 1f) * frame.widthPx).toInt().coerceIn(0, frame.widthPx)
                y0 = (roiNorm.top.coerceIn(0f, 1f) * frame.heightPx).toInt().coerceIn(0, frame.heightPx)
                x1 = (roiNorm.right.coerceIn(0f, 1f) * frame.widthPx).toInt().coerceIn(x0, frame.widthPx)
                y1 = (roiNorm.bottom.coerceIn(0f, 1f) * frame.heightPx).toInt().coerceIn(y0, frame.heightPx)
            } else {
                x0 = 0
                y0 = 0
                x1 = 0
                y1 = 0
            }
            NativePixels.evaluateIqaWithPolicy(
                rgbBytes = frame.rgbBytes,
                width = frame.widthPx,
                height = frame.heightPx,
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
                roiX0 = x0,
                roiY0 = y0,
                roiX1 = x1,
                roiY1 = y1,
            )
        } else null
}
