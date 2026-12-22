package com.visionassistant.domain.task

enum class TaskFailureReason {
    BUSY_REJECTED,
    RECOVERING,
    CAMERA_UNAVAILABLE,
    MODEL_NOT_INSTALLED,
    VLM_UNAVAILABLE,
    EMPTY_QUERY,
    MISSING_ANCHOR,
    TIMEOUT_SAFE,
    EXECUTION_CANCELLED,
    IQA_FAILED,
    NO_OUTPUT,
    ENGINE_UNAVAILABLE,
    INCOMPATIBLE_OUTPUT,
    RESOURCE_LIMIT,
}

class InferenceFailure(val reason: TaskFailureReason, cause: Throwable? = null) :
    RuntimeException(reason.name, cause)

data class ConversationTurn(
    val turnIndex: Int,
    val userQuestion: String,
    val assistantAnswer: String,
)
