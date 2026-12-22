package com.visionassistant.infrastructure.android.catalog

import android.app.ActivityManager
import android.content.Context
import android.os.Build
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.infrastructure.android.inference.NativeLibraries
import com.visionassistant.infrastructure.android.storage.disk.DiskSpace
import com.visionassistant.infrastructure.nativeapi.NativeRuntime
import java.io.File

internal class DeviceCapabilityProber(private val context: Context) {

    fun probeProfile(): DeviceProfile {
        val socRaw = readSocModel()
        val socUpper = socRaw.uppercase()
        val htpArch = detectQualcommHtpArch(socUpper)
        val socFamilyKey = resolveSocFamilyKey(socUpper)
        val nativeDir = context.applicationInfo.nativeLibraryDir
        val probe = probeLibraries(
            socUpper,
            bridge = { NativeRuntime.isLoaded && NativeRuntime.probeGraphBridge(nativeDir) },
            library = NativeRuntime::probeLibrary,
            htp = { rpc ->
                val path = File(nativeDir, NativeLibraries.QNN_HTP).takeIf(File::isFile)?.absolutePath
                    ?: NativeLibraries.QNN_HTP
                NativeRuntime.probeQnnHtpReady(path, rpc)
            },
        )

        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
        val memInfo = ActivityManager.MemoryInfo()
        am?.getMemoryInfo(memInfo)
        val totalRamMb = (memInfo.totalMem / (1024L * 1024L)).toInt()
        val availRamMb = (memInfo.availMem / (1024L * 1024L)).toInt()
        val freeDiskMb = freeDiskBytes() / (1024L * 1024L)

        val tier = resolveTier(socUpper, htpArch, probe.htpReady, probe.dlcReady)

        return DeviceProfile(
            manufacturer = Build.MANUFACTURER ?: "Android",
            deviceModel = Build.MODEL ?: "ARM64 Device",
            socModel = socRaw,
            socFamilyKey = socFamilyKey,
            htpArch = htpArch,
            totalRamMb = totalRamMb,
            availableRamMb = availRamMb,
            freeDiskMb = freeDiskMb,
            supportsOpenCl = probe.openCl,
            supportsHexagonCdsprpc = probe.rpc,
            recommendedTier = tier,
            htpSmokeProbePassed = probe.htpReady,
            genieRuntimeReady = GenieCompatibility.probe(
                Build.VERSION.SDK_INT, probe.htpReady, totalRamMb, NativeRuntime::probeLibrary,
            ),
        )
    }

    fun freeDiskBytes(): Long {
        val vaultDir = context.noBackupFilesDir.apply { mkdirs() }
        return DiskSpace.availableAt(vaultDir)
    }

    /** Library preflight only. Actual execution is established per graph by StageLedger. */
    internal data class Preflight(
        val rpc: Boolean = false,
        val htpReady: Boolean = false,
        val openCl: Boolean = false,
        val dlcReady: Boolean = false,
    )

    companion object {
        private val compiled = mapOf("SM8850" to "V81", "SM8750" to "V79", "SM8650" to "V75", "SM8550" to "V73")
        private val otherTargets = mapOf(
            "SM8635" to "V75", "SM7675" to "V73", "SM7475" to "V73",
            "SM8475" to "V69", "SM8450" to "V69",
        )
        private val chipset = Regex("(?<![A-Z0-9])(?:SM|QCM|QCS)[0-9]{4}(?![A-Z0-9])")
        private val vendor = Regex("(?<![A-Z0-9])(?:QCOM|QUALCOMM|SNAPDRAGON)(?![A-Z0-9])")
        private fun chip(socUpper: String) =
            chipset.findAll(socUpper.uppercase()).map { it.value }.distinct().singleOrNull()

        private fun isQualcomm(socUpper: String) = chip(socUpper) != null || vendor.containsMatchIn(socUpper.uppercase())

        fun detectQualcommHtpArch(socUpper: String): String {
            val key = chip(socUpper) ?: return "NONE"
            return compiled[key] ?: otherTargets[key] ?: "NONE"
        }

        fun resolveSocFamilyKey(socUpper: String): String =
            chip(socUpper)?.takeIf { it in compiled }?.lowercase() ?: "generic"

        fun variantKey(family: String, arch: String): String? {
            val known = compiled[family.uppercase()] ?: return null
            if (!known.equals(arch, ignoreCase = true)) return null
            return "htp-${known.lowercase()}-${family.lowercase()}"
        }

        internal fun probeLibraries(
            socUpper: String,
            bridge: () -> Boolean,
            library: (String) -> Boolean,
            htp: (String) -> Boolean,
        ): Preflight {
            if (!isQualcomm(socUpper) || !bridge() || !library(NativeLibraries.QNN_SYSTEM)) return Preflight()
            val target = compiled[chip(socUpper)]
            // Resolve the public soname through the app linker namespace, independently of vendor file visibility.
            val rpc = target != null && library(NativeLibraries.CDSPRPC)
            val ready = rpc && library(NativeLibraries.qnnHtpStub(target)) && htp(NativeLibraries.CDSPRPC)
            val openCl = library(NativeLibraries.OPENCL)
            // There is no DLC in the T1 download. Avoid paying for DLC on a CPU-only path.
            val dlc = !ready && openCl && library(NativeLibraries.QNN_MODEL_DLC) &&
                library(NativeLibraries.QNN_CPU) && library(NativeLibraries.QNN_GPU)
            return Preflight(rpc, ready, openCl, dlc)
        }

        fun resolveTier(
            socUpper: String,
            htpArch: String,
            htpSmokeProbePassed: Boolean,
            dlcReady: Boolean = false,
        ): PortabilityTier = when {
            htpSmokeProbePassed && variantKey(resolveSocFamilyKey(socUpper), htpArch) != null ->
                PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN
            dlcReady && isQualcomm(socUpper) -> PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE
            else -> PortabilityTier.TIER_3_PORTABLE_ORT_LITERT
        }
    }

    private fun readSocModel(): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            val s = Build.SOC_MODEL
            if (!s.isNullOrBlank() && !s.equals(Build.UNKNOWN, ignoreCase = true)) {
                return s.trim()
            }
        }
        return (Build.HARDWARE ?: Build.BOARD ?: "ARM64").trim()
    }
}
