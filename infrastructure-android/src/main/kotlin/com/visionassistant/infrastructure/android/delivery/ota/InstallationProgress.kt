package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.BundleId

/**
 * One scale covers the entire installation, including offline resumes.
 * This measures the installed plan, including files already available in staging. It is not
 * a network traffic meter. Only successful verification of the whole plan may publish 100.
 */
internal class InstallationProgress(weights: Map<BundleId, Long>, pending: Set<BundleId>) {
    private val weights = weights.toMap()
    private val total = weights.values.sum()
    private val done = weights.mapValuesTo(mutableMapOf()) { (id, size) -> if (id in pending) 0L else size }

    init {
        require(pending.all { it in weights } && weights.values.all { it >= 0L })
        require(total in 1..Long.MAX_VALUE / 100L)
    }

    val percent get() = (done.values.sum() * 100L / total).coerceAtMost(99L).toInt()
    val totalMb: Long get() = (total + 1_048_575L) / 1_048_576L
    val downloadedMb: Long get() = (done.values.sum() / 1_048_576L).coerceAtMost(totalMb)

    fun record(id: BundleId, prepared: Long): Int {
        done[id] = prepared.coerceIn(done.getValue(id), weights.getValue(id))
        return percent
    }
}
