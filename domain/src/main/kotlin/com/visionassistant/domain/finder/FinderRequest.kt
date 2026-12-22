package com.visionassistant.domain.finder

/** A draft has one interpretation. Both input guidance and submission consume this decision. */
sealed interface FinderRequest {
    data object Empty : FinderRequest
    data object Negated : FinderRequest
    data object Multiple : FinderRequest
    data class Confirm(val match: TargetLexiconMatch, val omitted: String? = null) : FinderRequest
    data class Track(val match: TargetLexiconMatch) : FinderRequest
    data class Scan(val description: String) : FinderRequest
}
