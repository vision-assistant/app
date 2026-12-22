package com.visionassistant.domain.finder

import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.RectNorm

data class TargetLexiconMatch(
    val classId: Int,
    val canonicalVi: String,
    val enLabel: String,
    val matchedPhraseVi: String,
)

sealed interface TargetParseResult {
    data class ExactSupported(val match: TargetLexiconMatch) : TargetParseResult
    data class ModifiedRequiresConfirm(
        val match: TargetLexiconMatch,
        val strippedModifiersVi: String,
        val originalQueryVi: String,
    ) : TargetParseResult
    data class ShortNameRequiresConfirm(val match: TargetLexiconMatch) : TargetParseResult
    data class Unsupported(val rawQueryVi: String) : TargetParseResult
}

/** Rotation speed averaged over the sensor window. This is not a visual estimate of object motion. */
data class RotationSample(val elapsedMs: Long, val rmsRadSec: Float)

enum class TrackingHint { POSITION, VERIFYING, MOVE_SLOWER }

data class GuidanceUpdate(
    val targetNameVi: String,
    val zone: SpatialZone,
    val zoneChanged: Boolean,
    val shouldSpeakReminder: Boolean,
    val smoothedCenterX: Float?,
    val bestBoxNorm: RectNorm?,
    val confidence: Float,
    val matchingCount: Int,
    val targetSwitched: Boolean,
    val frameSeq: Long,
    val visibleBoxes: List<DetectionBox> = emptyList(),
    val hint: TrackingHint = TrackingHint.POSITION,
    // The box coordinate system is the upright, cropped RGB frame.
    val frameWidthPx: Int = 0,
    val frameHeightPx: Int = 0,
)
