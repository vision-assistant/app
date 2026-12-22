package com.visionassistant.application.port.delivery

import com.visionassistant.domain.task.ModelRole

/** Startup health only. No user media, performance sampling, test endpoints or score reporting. */
fun interface ModelSmoke {
    suspend fun check(id: ModelRole, retryInterrupted: Boolean): SmokeResult
}

/** Optional parallel batch smoke contract running light branches concurrently before VLM. */
interface BatchModelSmoke : ModelSmoke {
    suspend fun checkAll(retryInterrupted: Boolean, onModelResult: (ModelRole, SmokeResult) -> Unit)
}

enum class SmokeResult { PASS, INVALID, RESOURCES, INTERRUPTED, STORAGE }
