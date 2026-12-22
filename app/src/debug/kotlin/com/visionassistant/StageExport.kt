package com.visionassistant

import com.visionassistant.infrastructure.android.inference.StageRecord
import java.io.PrintWriter

/** Only an explicit debug request can print the stage ring. No views, media or user input are traversed. */
internal object StageExport {
    const val OPTION = "--va-stages"
    private const val PREFIX = "VA_STAGE\t"

    fun requested(args: Array<out String>?): Boolean = args?.contains(OPTION) == true

    fun write(debuggable: Boolean, writer: PrintWriter, snapshot: () -> List<StageRecord>) {
        if (!debuggable) return
        writer.println(PREFIX + StageRecord.HEADER)
        snapshot().forEach { writer.println(PREFIX + it.asTsv()) }
    }
}
