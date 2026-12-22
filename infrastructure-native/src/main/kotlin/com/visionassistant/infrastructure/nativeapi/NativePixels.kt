package com.visionassistant.infrastructure.nativeapi

import com.visionassistant.data.nativebridge.NativeJniBridge
import java.nio.ByteBuffer

object NativePixels {
    const val ENHANCE_NONE = NativeJniBridge.ENHANCE_NONE
    const val ENHANCE_CURRENCY_COLOR = NativeJniBridge.ENHANCE_CURRENCY_COLOR

    fun convertYuv420AndEvaluateIqaWithPolicy(
        yBuf: ByteBuffer,
        yRowStride: Int,
        uBuf: ByteBuffer,
        uvRowStride: Int,
        uvPixelStride: Int,
        vBuf: ByteBuffer,
        srcWidth: Int,
        srcHeight: Int,
        rotationDeg: Int,
        darkLumaThreshold: Float,
        glareLumaThreshold: Int,
        sharpnessPercentile: Float,
        tileGlareFractionThreshold: Float,
        flatDarkOcclusionSharpMax: Float,
        flatDarkOcclusionLumaMax: Float,
        fingerOcclusionSharpMax: Float,
        fingerOcclusionLumaMax: Float,
        fingerOcclusionRedOverGreenMin: Float,
        fingerOcclusionRedOverBlueMin: Float,
        lapStepDivisor: Int,
        outIqa6: FloatArray,
    ): ByteArray? =
        NativeJniBridge.nativeConvertYuv420AndEvaluateIqaWithPolicy(
            yBuf, yRowStride, uBuf, uvRowStride, uvPixelStride, vBuf, srcWidth, srcHeight, rotationDeg,
            darkLumaThreshold, glareLumaThreshold, sharpnessPercentile, tileGlareFractionThreshold,
            flatDarkOcclusionSharpMax, flatDarkOcclusionLumaMax, fingerOcclusionSharpMax,
            fingerOcclusionLumaMax, fingerOcclusionRedOverGreenMin, fingerOcclusionRedOverBlueMin,
            lapStepDivisor, outIqa6,
        )

    fun resizeRgbBilinear(rgbBytes: ByteArray, srcW: Int, srcH: Int, dstW: Int, dstH: Int): ByteArray? =
        NativeJniBridge.nativeResizeRgbBilinear(rgbBytes, srcW, srcH, dstW, dstH)

    fun enhanceRgbForTask(rgbBytes: ByteArray, width: Int, height: Int, mode: Int): ByteArray? =
        NativeJniBridge.nativeEnhanceRgbForTask(rgbBytes, width, height, mode)

    fun prepareVlmRgb512(rgbBytes: ByteArray, srcW: Int, srcH: Int, mode: Int): ByteArray? =
        NativeJniBridge.nativePrepareVlmRgb512(rgbBytes, srcW, srcH, mode)

    fun evaluateIqaWithPolicy(
        rgbBytes: ByteArray,
        width: Int,
        height: Int,
        darkLumaThreshold: Float,
        glareLumaThreshold: Int,
        sharpnessPercentile: Float,
        tileGlareFractionThreshold: Float,
        flatDarkOcclusionSharpMax: Float,
        flatDarkOcclusionLumaMax: Float,
        fingerOcclusionSharpMax: Float,
        fingerOcclusionLumaMax: Float,
        fingerOcclusionRedOverGreenMin: Float,
        fingerOcclusionRedOverBlueMin: Float,
        lapStepDivisor: Int,
        roiX0: Int,
        roiY0: Int,
        roiX1: Int,
        roiY1: Int,
    ): FloatArray? =
        NativeJniBridge.nativeEvaluateIqaWithPolicy(
            rgbBytes, width, height, darkLumaThreshold, glareLumaThreshold, sharpnessPercentile,
            tileGlareFractionThreshold, flatDarkOcclusionSharpMax, flatDarkOcclusionLumaMax,
            fingerOcclusionSharpMax, fingerOcclusionLumaMax, fingerOcclusionRedOverGreenMin,
            fingerOcclusionRedOverBlueMin, lapStepDivisor, roiX0, roiY0, roiX1, roiY1,
        )
}
