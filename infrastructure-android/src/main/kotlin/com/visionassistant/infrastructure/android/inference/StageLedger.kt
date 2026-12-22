package com.visionassistant.infrastructure.android.inference

import com.visionassistant.domain.task.InferenceFailure
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.TaskFailureReason
import java.util.ArrayDeque
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** No names of targets, questions, transcripts, answers or images in the trace. */
data class StageRecord(
    val sequence: Long,
    val call: Long,
    val attempt: Int,
    /** Monotonic System.nanoTime clock, shared by the UI and audio thread in this process. */
    val recordedUs: Long,
    val model: ModelRole,
    val stage: String,
    val route: String,
    val revision: String,
    val status: String,
    val elapsedUs: Long,
) {
    /** The dump contains only the fixed fields below. There is no free-form message field. */
    fun asTsv(): String = listOf(sequence, call, attempt, recordedUs, model.wireId, stage, route, revision,
        status, elapsedUs).joinToString("\t")

    companion object {
        const val HEADER = "sequence\tcall\tattempt\trecorded_us\tmodel\tstage\troute\trevision\tstatus\telapsed_us"
    }
}

internal class StageLedger(
    val enabled: Boolean = true,
    private val nanoClock: () -> Long = System::nanoTime,
) {
    private val history = ArrayDeque<StageRecord>()
    private val calls = AtomicLong()
    private var serial = 0L

    /** One native operation, e.g. one audio segment or one frame. Attempts restart at one for every call. */
    internal inner class Call internal constructor(
        val id: Long,
        val model: ModelRole,
        val revision: String,
    ) {
        private var attempts = 0
        fun nextAttempt() = ++attempts
        fun record(attempt: Int, stage: String, route: String, status: String, us: Long) {
            if (enabled) append(this, attempt, stage, route, status, us)
        }
    }

    fun begin(model: ModelRole, revision: String) = Call(calls.incrementAndGet(), model, revision)

    @Synchronized
    private fun append(call: Call, attempt: Int, stage: String, route: String, status: String, us: Long) {
        if (history.size >= CAPACITY) history.removeFirst()
        history.addLast(StageRecord(++serial, call.id, attempt, nanoClock() / 1_000,
            call.model, stage, route, call.revision, status, us))
    }
    @Synchronized fun snapshot(): List<StageRecord> = history.toList()
    private companion object { const val CAPACITY = 192 }
}

/** Remember a working route only for the same model revision. Never retry an empty but valid detection. */
internal class RouteSelector {
    private data class Selection(val revision: String, val route: String)
    private val preferred = ConcurrentHashMap<ModelRole, Selection>()

    fun forget(model: ModelRole) { preferred.remove(model) }
    fun clear() = preferred.clear()

    suspend fun <T, R : Any> execute(
        model: ModelRole,
        revision: String,
        candidates: List<T>,
        key: (T) -> String,
        onCandidateFailed: (T) -> Unit = {},
        attempt: (T) -> R?,
    ): R {
        if (candidates.isEmpty()) throw InferenceFailure(TaskFailureReason.MODEL_NOT_INSTALLED)
        val previous = preferred[model]?.takeIf { it.revision == revision }?.route
        val order = if (previous == null || key(candidates.first()) == previous) candidates
            else candidates.sortedByDescending { key(it) == previous }
        var failure: InferenceFailure? = null
        for (candidate in order) {
            currentCoroutineContext().ensureActive()
            try {
                val value = attempt(candidate)
                if (value == null) {
                    onCandidateFailed(candidate)
                    continue
                }
                currentCoroutineContext().ensureActive()
                preferred[model] = Selection(revision, key(candidate))
                return value
            } catch (e: InferenceFailure) {
                if (e.reason != TaskFailureReason.INCOMPATIBLE_OUTPUT) throw e
                onCandidateFailed(candidate)
                failure = e
            }
        }
        preferred.remove(model)
        throw failure ?: InferenceFailure(TaskFailureReason.ENGINE_UNAVAILABLE)
    }
}
