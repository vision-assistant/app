package com.visionassistant.infrastructure.nativeapi

import com.visionassistant.data.nativebridge.NativeJniBridge

object NativeRuntime {
    val isLoaded: Boolean get() = NativeJniBridge.isNativeLoaded

    fun configureEnvironment(skelDir: String, nativeLibDir: String): Boolean =
        NativeJniBridge.nativeConfigureEnvironment(skelDir, nativeLibDir)

    fun setThermalLevel(level: Int) {
        if (isLoaded) NativeJniBridge.nativeSetThermalLevel(level)
    }

    fun unloadPrefix(prefix: String) =
        NativeJniBridge.nativeUnloadPrefix(prefix)

    fun probeGraphBridge(nativeLibDir: String): Boolean =
        NativeJniBridge.nativeProbeGraphBridge(nativeLibDir)

    fun probeLibrary(soName: String): Boolean =
        NativeJniBridge.nativeProbeLibrary(soName)

    fun probeQnnHtpReady(htpBackendPath: String, cdsprpcPath: String): Boolean =
        NativeJniBridge.nativeProbeQnnHtpReady(htpBackendPath, cdsprpcPath)

    fun readMemoryStatsMb(): IntArray? =
        NativeJniBridge.nativeReadMemoryStatsMb()
}
