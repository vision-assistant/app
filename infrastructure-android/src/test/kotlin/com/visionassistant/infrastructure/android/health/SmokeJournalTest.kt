package com.visionassistant.infrastructure.android.health

import com.visionassistant.application.port.delivery.SmokeResult
import com.visionassistant.domain.task.ModelRole
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class SmokeJournalTest {
    private val model = ModelRole.TEXT_TO_SPEECH

    private fun examine(test: suspend (SmokeJournal, File) -> Unit) = runTest {
        val dir = createTempDirectory("health").toFile()
        try { test(SmokeJournal(dir), dir) } finally { dir.deleteRecursively() }
    }

    @Test fun onlyExactPassesSurviveRestartAndOnlyFailuresRerun() = examine { journal, dir ->
        val calls = mutableListOf<ModelRole>()
        for (round in 0..2) {
            val current = if (round == 0) journal else SmokeJournal(dir)
            for (id in ModelRole.entries) {
                val expected = if (round == 0 && id == model) SmokeResult.INVALID else SmokeResult.PASS
                val result = current.verify(id, "install-A", round > 0) { calls += id; expected }
                assertEquals(expected, result)
            }
        }
        assertEquals(ModelRole.entries.toList() + model, calls)
        for (id in ModelRole.entries) {
            assertEquals(SmokeResult.RESOURCES,
                journal.verify(id, "install-B", false) { SmokeResult.RESOURCES })
            assertEquals(SmokeResult.PASS, journal.verify(id, "install-B", false) { SmokeResult.PASS })
        }
        assertEquals(6, dir.listFiles()!!.size)
        assertTrue(dir.listFiles()!!.all { it.readText().matches(Regex("ok [a-f0-9]{64}")) })
    }

    @Test fun killedProcessDoesNotCauseAnotherAutomaticNativeCrash() = examine { journal, dir ->
        val record = File(dir, model.wireId)
        var pending = ""
        journal.verify(model, "install", false) {
            pending = record.readText()
            SmokeResult.PASS
        }
        record.writeText(pending)
        assertEquals(SmokeResult.INTERRUPTED,
            SmokeJournal(dir).verify(model, "install", false) { error("unattended retry") })
        assertEquals(SmokeResult.PASS,
            SmokeJournal(dir).verify(model, "install", true) { SmokeResult.PASS })
        assertEquals(SmokeResult.PASS,
            SmokeJournal(dir).verify(model, "install", false) { error("repeat") })
    }

    @Test fun concurrentStartsShareOneSuccessfulNativeInvocation() = examine { journal, _ ->
        var count = 0
        coroutineScope {
            val first = async { journal.verify(model, "a", false) { count++; delay(10); SmokeResult.PASS } }
            val second = async { journal.verify(model, "a", false) { count++; SmokeResult.PASS } }
            assertEquals(SmokeResult.PASS, first.await())
            assertEquals(SmokeResult.PASS, second.await())
        }
        assertEquals(1, count)
    }

    @Test fun cancellationAndMalformedStampDoNotConferReadiness() = examine { journal, dir ->
        val record = File(dir, model.wireId)
        record.writeText("ok ")
        val started = CompletableDeferred<Unit>()
        coroutineScope {
            val task = launch {
                journal.verify(model, "test", false) { started.complete(Unit); awaitCancellation() }
            }
            started.await()
            task.cancelAndJoin()
        }
        assertFalse(record.exists())
        assertEquals(SmokeResult.INVALID, journal.verify(model, "test", false) { SmokeResult.INVALID })
        assertFalse(record.exists())
    }

    @Test fun readOnlyJournalMustNeverClaimSuccess() = examine { _, dir ->
        val broken = File(dir, "blocked").apply { writeText("not a directory") }
        val result = SmokeJournal(broken).verify(model, "test", false) { error("no safe journal") }
        assertEquals(SmokeResult.STORAGE, result)
    }
}
