package com.visionassistant.infrastructure.android.delivery.transport

import java.security.MessageDigest

internal fun sha256Hex(bytes: ByteArray): String =
    MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
