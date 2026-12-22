package com.visionassistant.domain.vision

import kotlin.math.max
import kotlin.math.min

data class RectNorm(
    val left: Float,
    val top: Float,
    val right: Float,
    val bottom: Float,
) {
    val width: Float get() = (right - left).coerceAtLeast(0f)
    val height: Float get() = (bottom - top).coerceAtLeast(0f)
    val centerX: Float get() = ((left + right) * 0.5f).coerceIn(0f, 1f)
    val centerY: Float get() = ((top + bottom) * 0.5f).coerceIn(0f, 1f)
    val area: Float get() = width * height

    fun iouWith(other: RectNorm): Float {
        val interL = max(left, other.left)
        val interT = max(top, other.top)
        val interR = min(right, other.right)
        val interB = min(bottom, other.bottom)
        val interArea = (interR - interL).coerceAtLeast(0f) * (interB - interT).coerceAtLeast(0f)
        val union = area + other.area - interArea
        return if (union <= 1e-6f) 0f else interArea / union
    }

    fun ioMinWith(other: RectNorm): Float {
        val interL = max(left, other.left)
        val interT = max(top, other.top)
        val interR = min(right, other.right)
        val interB = min(bottom, other.bottom)
        val interArea = (interR - interL).coerceAtLeast(0f) * (interB - interT).coerceAtLeast(0f)
        val minArea = min(area, other.area)
        return if (minArea <= 1e-6f) 0f else interArea / minArea
    }

    fun touchesBorder(eps: Float = 0.02f): Boolean =
        left <= eps || top <= eps || right >= 1f - eps || bottom >= 1f - eps
}

object VlmEnhanceMode {
    const val ENHANCE_NONE = 0
    const val ENHANCE_CURRENCY_COLOR = 1
    const val ENHANCE_OCR_CONTRAST = 2
    const val ENHANCE_LOW_LIGHT_MILD = 3
}

data class DetectionBox(
    val classId: Int,
    val label: String,
    val score: Float,
    val boxNorm: RectNorm,
)

data class PostureSnapshot(
    val gyroRmsRadPerSec: Float,
    val pitchDegrees: Float,
    val isSteady: Boolean,
    val isPitchAcceptable: Boolean,
    val rollDegrees: Float = 0f,
)

/** Observed state of the bound rear camera, never a prediction from the last tap. */
enum class CameraLight { UNAVAILABLE, OFF, ON }

enum class IqaIssue {
    OK_VALID,
    LENS_OCCLUDED_CHECK_FINGER,
    TOO_DARK_ENABLE_TORCH,
    TOO_DARK_NO_TORCH,
    TOO_DARK_AFTER_LIGHT,
    LIGHT_FAILED,
    OVEREXPOSED_BACKLIGHT,
    LOW_DETAIL,
    CAMERA_MOVING,
    MEASUREMENT_UNAVAILABLE,
    SPECULAR_GLARE_TILT_SLIGHTLY,
    EXTREME_PITCH_ANGLE,
}

data class IqaReport(
    val passed: Boolean,
    /** 90th percentile across 64 tiles of mean absolute Laplacian magnitude. */
    val laplacianP90: Float,
    val meanLuma: Float,
    val darkTileRatio: Float,
    val glareTileRatio: Float,
    val guidanceReason: IqaIssue,
    val occludedClusterRatio: Float = 0f,
    val colorCastStrength: Float = 0f,
)
