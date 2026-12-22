package com.visionassistant.application.workspace.generation

import com.visionassistant.domain.task.result.TaskOutput
import kotlinx.coroutines.flow.FlowCollector
import kotlinx.coroutines.flow.asFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class VlmStreamTest {
    @Test fun repeatedReceiptRowsNeverEraseTheFollowingAmountOrDependOnChunkSize() = runTest {
        val row = "Cà phê sữa đá 15.000 đồng.\n"
        val receipt = row + row + "Trà sen 20.000 đồng.\n" + row + "Tổng cộng 65.000 đồng."
        for (stride in listOf(1, 4, 19, receipt.length)) {
            val events = mutableListOf<TaskOutput>()
            val collector = FlowCollector<TaskOutput> { events.add(it) }
            val result = collector.collectClauseStreamedVlm(receipt.chunked(stride).asFlow(), emitPartialUi = true)
            assertFalse(result.abortedExternally)
            assertEquals(receipt, result.text)
            assertTrue(events.all { receipt.startsWith(it.streamText) })
            assertTrue(events.zipWithNext().all { (a, b) -> b.streamText.startsWith(a.streamText) })
            val speech = events.mapNotNull { it.latestClauseForTts }.joinToString(" ")
            assertEquals(receipt.replace('\n', ' '), speech)
        }
    }

    @Test fun staleCaptureCannotFlushAPendingClauseOrCommitAnAnswer() = runTest {
        val events = mutableListOf<TaskOutput>()
        val collector = FlowCollector<TaskOutput> { events.add(it) }
        var active = true
        val source = kotlinx.coroutines.flow.flow {
            emit("Tổng")
            active = false
            emit(" cộng")
        }
        val result = collector.collectClauseStreamedVlm(source) { active }
        assertTrue(result.abortedExternally)
        assertTrue(result.text.isEmpty())
        assertTrue(events.isEmpty())
    }
}
