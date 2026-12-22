package com.visionassistant.domain.sign

import com.visionassistant.domain.vision.DetectionBox
import com.visionassistant.domain.vision.RectNorm

data class SignDetectionResult(
    val boxes: List<DetectionBox>,
    val placardEdgePassed: Boolean = false,
    val hadAmbiguousMargin: Boolean = false,
    val candidateRoiBox: RectNorm? = null,
    val candidateIsUnion: Boolean = false,
)

data class SignEntry(
    val classId: Int,
    val enKey: String,
    val standardCode: String,
    val categoryVi: String,
    val titleVi: String,
    val guidanceVi: String,
    val blockedSafetyClass: Boolean = false,
)
