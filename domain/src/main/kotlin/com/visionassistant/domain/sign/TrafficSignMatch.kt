package com.visionassistant.domain.sign

import com.visionassistant.domain.vision.DetectionBox

data class TrafficSignMatch(
    val detection: DetectionBox,
    val signInfo: SignEntry?,
) {
    fun formatVi(): String {
        val entry = signInfo
        return when {
            entry == null || entry.blockedSafetyClass -> "Chưa xác định được biển."
            else -> listOf(entry.titleVi.trimEnd('.') + ".", entry.guidanceVi)
                .filter(String::isNotBlank).joinToString(" ")
        }
    }
}
