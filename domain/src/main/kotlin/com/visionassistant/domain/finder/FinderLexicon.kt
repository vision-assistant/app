package com.visionassistant.domain.finder

enum class SpatialZone {
    LEFT,
    CENTER,
    RIGHT,
    NOT_FOUND,
}

data class CocoEntry(
    val classId: Int,
    val enLabel: String,
    val primaryVi: String,
    val synonymsVi: List<String>,
)
