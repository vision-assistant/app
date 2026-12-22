package com.visionassistant.infrastructure.android.health

import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.domain.task.ModelRole
import java.io.File
import java.io.IOException
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** Internal installation journal, under noBackupFilesDir. Neither payloads nor model answers are written. */
internal class SmokeJournal(private val folder: File) {
    private val locks = ConcurrentHashMap<ModelRole, Mutex>()

    suspend fun verify(
        model: ModelRole,
        installation: String,
        retryInterrupted: Boolean,
        exercise: suspend () -> SmokeResult,
    ): SmokeResult = locks.computeIfAbsent(model) { Mutex() }.withLock {
        require(installation.isNotBlank())
        val token = MessageDigest.getInstance("SHA-256").digest(installation.toByteArray())
            .joinToString("") { "%02x".format(it.toInt() and 255) }
        val record = File(folder, model.wireId)
        val prior = try {
            if (record.isFile && record.length() <= MAX_STAMP) record.readText() else null
        } catch (_: IOException) {
            null
        }
        if (prior == "ok $token") return@withLock SmokeResult.PASS
        // A killed process or native crash must not loop on the next cold start.
        if (prior == "running $token" && !retryInterrupted) return@withLock SmokeResult.INTERRUPTED
        if (!put(record, "running $token")) return@withLock SmokeResult.STORAGE
        var committed = false
        try {
            currentCoroutineContext().ensureActive()
            val outcome = exercise()
            currentCoroutineContext().ensureActive()
            if (outcome == SmokeResult.PASS) {
                committed = put(record, "ok $token")
                if (!committed) return@withLock SmokeResult.STORAGE
            }
            outcome
        } finally {
            // Ordinary cancellation is not a crash. A clean retry needs no second confirmation.
            if (!committed) record.delete()
        }
    }

    private fun put(target: File, value: String): Boolean {
        val next = File(folder, target.name + ".new")
        return try {
            folder.mkdirs()
            next.outputStream().use {
                it.write(value.toByteArray())
                it.fd.sync()
            }
            val moved = next.renameTo(target)
            if (!moved) next.delete()
            moved
        } catch (_: IOException) {
            next.delete()
            false
        }
    }

    private companion object { const val MAX_STAMP = 80L }
}
