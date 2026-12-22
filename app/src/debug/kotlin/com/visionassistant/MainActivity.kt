package com.visionassistant

import android.content.pm.ApplicationInfo
import java.io.FileDescriptor
import java.io.PrintWriter

/** Only debug builds export non-content stage data through Android dumpsys. */
class MainActivity : AssistantActivity() {
    override fun dump(prefix: String, fd: FileDescriptor?, writer: PrintWriter, args: Array<out String>?) {
        if (!StageExport.requested(args)) return super.dump(prefix, fd, writer, args)
        StageExport.write(applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE != 0, writer) {
            (application as VisionAssistantApplication).services.recentStages()
        }
    }
}
