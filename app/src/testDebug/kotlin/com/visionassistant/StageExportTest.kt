package com.visionassistant

import com.visionassistant.domain.task.ModelRole
import com.visionassistant.infrastructure.android.inference.StageRecord
import java.io.PrintWriter
import java.io.StringWriter
import org.junit.Assert.*
import org.junit.Test

class StageExportTest {
    @Test fun ordinaryAndReleaseRequestsCannotReadStageHistory() {
        assertFalse(StageExport.requested(null))
        assertFalse(StageExport.requested(arrayOf("--other")))
        assertTrue(StageExport.requested(arrayOf("--va-stages")))
        val sink = StringWriter()
        StageExport.write(false, PrintWriter(sink)) { error("must not read history") }
        assertTrue(sink.buffer.isEmpty())
    }

    @Test fun dumpOnlyIncludesTechnicalColumns() {
        val sink = StringWriter()
        val record = StageRecord(15, 6, 2, 1800, ModelRole.BANKNOTE_FUSION, "classifier",
            "libQnnCpu.so", "fixture", "ok", 125)
        StageExport.write(true, PrintWriter(sink)) { listOf(record) }
        val lines = sink.toString().trimEnd().lines()
        assertEquals(2, lines.size)
        assertEquals("VA_STAGE\t" + StageRecord.HEADER, lines.first())
        assertEquals("VA_STAGE\t15\t6\t2\t1800\tvnd-banknote-fusion\tclassifier\tlibQnnCpu.so\tfixture\tok\t125", lines.last())
    }
}
