package com.visionassistant.application.api

import com.visionassistant.domain.task.ConversationTurn

data class ConversationState(
    val transcript: List<ConversationTurn> = emptyList(),
    val pending: TurnInFlight? = null,
    val reducedContext: Boolean = false,
    val failedQuestion: String? = null,
    // Per-turn meaning survives a new draft, microphone errors and subsequent replies.
    val warningTurns: Set<Int> = emptySet(),
) {
    val latestTurn: Int get() = transcript.lastOrNull()?.turnIndex ?: 0
}
