package com.visionassistant.infrastructure.android.delivery.ota

/** Budget only space already available to the app. Never count evictable caches as free. */
internal object InstallationSpace {
    const val MIB = 1024L * 1024L
    const val RESERVE_BYTES = 64L * MIB

    fun canCopy(available: Long, payload: Long): Boolean =
        payload > 0L && available >= RESERVE_BYTES && payload <= available - RESERVE_BYTES
}
