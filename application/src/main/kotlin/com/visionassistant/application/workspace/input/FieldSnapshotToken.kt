package com.visionassistant.application.workspace.input

data class FieldSnapshotToken(
    val fieldId: String,
    val epochAtStart: Long,
    val initialTextSnapshot: String,
) {
    fun canCommitTranscript(currentEpoch: Long, currentFieldText: String): Boolean {
        return currentEpoch == epochAtStart && currentFieldText == initialTextSnapshot
    }
}
