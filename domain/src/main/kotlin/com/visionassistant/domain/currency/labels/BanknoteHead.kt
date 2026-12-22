package com.visionassistant.domain.currency.labels

/**
 * Classifier index order is part of the release ABI. The detector always uses the
 * lexical order of the original nine labels. Only the second contract has a rejection logit.
 */
enum class BanknoteHead(val hasRejection: Boolean) {
    VND_LEXICAL(false),
    VND_ASCENDING_WITH_OTHER(true);

    val labels: List<Long> get() = if (hasRejection) sorted else detector
    val outputs: Int get() = labels.size + if (hasRejection) 1 else 0
    companion object {
        val detector = listOf(100_000L, 10_000L, 1_000L, 200_000L, 20_000L, 2_000L, 500_000L, 50_000L, 5_000L)
        private val sorted = detector.sorted()
    }
}
