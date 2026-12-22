package com.visionassistant.infrastructure.android.inference

import com.visionassistant.domain.task.ModelRole
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

class StageLedgerTest {
    @Test fun partialFailureAndInterleavedSpeechHaveIndependentIdentifiers() = runTest {
        var tick = 0L
        val ledger = StageLedger { tick.also { tick += 1000 } }
        val model = ModelRole.BANKNOTE_FUSION
        val selector = RouteSelector()
        val routes = listOf("libQnnGpu.so", "libQnnCpu.so", "libonnxruntime.so")
        val call = ledger.begin(model, "snapshot")
        val result = selector.execute(model, "snapshot", routes, { it }) { route ->
            val n = call.nextAttempt()
            call.record(n, "detector", route, "ok", 7)
            if (n == 1) {
                val spoken = ledger.begin(ModelRole.TEXT_TO_SPEECH, "snapshot")
                spoken.record(spoken.nextAttempt(), "espeak+piper_mono", routes[2], "ok", 30)
                call.record(n, "classifier", route, "invalid", 6)
                null
            } else {
                call.record(n, "classifier", route, "ok", 3)
                route
            }
        }
        assertEquals(routes[1], result)
        val snapshot = ledger.snapshot()
        assertEquals(listOf(1L,2L,1L,1L,1L), snapshot.map { it.call })
        assertEquals(listOf(1,1,1,2,2), snapshot.map { it.attempt })
        assertEquals((0L..4L).toList(), snapshot.map { it.recordedUs })
        val again = ledger.begin(model, "snapshot")
        selector.execute(model, "snapshot", routes, { it }) { route ->
            again.record(again.nextAttempt(), "detector", route, "ok", 2)
            route
        }
        val next = ledger.snapshot().last()
        assertEquals(routes[1], next.route)
        assertEquals(3L, next.call)
        assertEquals(1, next.attempt)
        assertEquals(5, snapshot.size)
    }

    @Test fun truncationIsVisibleAndDoesNotRenumberRequests() {
        val ledger = StageLedger()
        repeat(200) {
            val call = ledger.begin(ModelRole.OBJECT_DETECTOR, "fixture")
            call.record(call.nextAttempt(), "detector", "libonnxruntime.so", "ok", 2)
        }
        val rows = ledger.snapshot()
        assertEquals(192, rows.size)
        assertEquals(9L, rows.first().sequence)
        assertEquals(200L, rows.last().call)
    }
}
