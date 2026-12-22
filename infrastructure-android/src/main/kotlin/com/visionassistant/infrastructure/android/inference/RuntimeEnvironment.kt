package com.visionassistant.infrastructure.android.inference

import android.content.Context
import com.visionassistant.infrastructure.nativeapi.NativeRuntime
import java.io.File

/** The only DSP files exposed to the native bridge live under the verified runtime root. */
internal object RuntimeEnvironment {
    fun configure(context: Context, runtimeRootPath: String) {
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val skeleton = if (runtimeRootPath.isBlank()) "" else File(runtimeRootPath, "dsp").listFiles()
            .orEmpty().filter { it.isDirectory && it.name.matches(Regex("v[0-9]+")) }
            .sortedBy { it.name }.joinToString(";") { it.absolutePath }
        NativeRuntime.configureEnvironment(skeleton, nativeDir)
    }
}
