package com.visionassistant.infrastructure.android.catalog

import com.visionassistant.domain.task.model.PortabilityTier
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test

class PreflightTest {
    private val probe = DeviceCapabilityProber
    private val htp = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN
    private val dlc = PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE
    private val ort = PortabilityTier.TIER_3_PORTABLE_ORT_LITERT

    @Test fun compiledTargetRequiresExactFamilyAndArchitecture() {
        val targets = listOf("SM8550" to "V73", "SM8650" to "V75", "SM8750" to "V79", "SM8850" to "V81")
        for ((family, arch) in targets) {
            val soc = "Qualcomm ${family.lowercase()}-AB"
            assertEquals(family.lowercase(), probe.resolveSocFamilyKey(soc))
            assertEquals(arch, probe.detectQualcommHtpArch(soc))
            for ((_, observed) in targets) {
                val expected = if (observed == arch) htp else ort
                assertEquals(expected, probe.resolveTier(soc, observed, htpSmokeProbePassed = true))
            }
        }
        for (label in listOf("ELITE", "SM88500", "SM8750X", "XSM8650", "SM8550/SM8750", "SM8550_0 SM8850")) {
            assertEquals("generic", probe.resolveSocFamilyKey(label))
            assertFalse(probe.resolveTier(label, "V79", true) == htp)
        }
        assertNull(probe.variantKey("sm8750", "V81"))
    }

    @Test fun dlcIsIndependentOfRpcAndNoDlcIsRequiredToChooseHtp() {
        val report = File("build/reports/delivery/preflight.tsv").apply { requireNotNull(parentFile).mkdirs() }
        report.writeText("soc\tmissing\tcallback\tchosen\tcalls\n")
        fun verify(soc: String, missing: String, expected: PortabilityTier, callback: Boolean = true) {
            val calls = mutableListOf<String>()
            val result = probe.probeLibraries(soc,
                bridge = { calls += "bridge"; missing != "bridge" },
                library = { calls += it; it != missing },
                htp = { assertEquals("libcdsprpc.so", it); calls += "callback"; callback },
            )
            val tier = probe.resolveTier(soc, probe.detectQualcommHtpArch(soc), result.htpReady, result.dlcReady)
            assertEquals("$soc, $missing", expected, tier)
            if (expected == htp) assertFalse("libQnnGpu.so" in calls)
            if (missing == "bridge" || missing == "libcdsprpc.so") assertFalse("callback" in calls)
            report.appendText(listOf(soc, missing, callback, tier, calls.joinToString(",")).joinToString("\t") + "\n")
        }
        for ((chip, version) in listOf("SM8550" to "73", "SM8650" to "75", "SM8750" to "79", "SM8850" to "81")) {
            verify(chip, "-", htp)
            verify(chip, "libOpenCL.so", htp)
            verify(chip, "libcdsprpc.so", dlc)
            verify(chip, "libQnnHtpV${version}Stub.so", dlc)
            verify(chip, "-", dlc, callback = false)
            verify(chip, "libOpenCL.so", ort, callback = false)
            verify(chip, "bridge", ort)
            verify(chip, "libQnnSystem.so", ort)
        }
        for (soc in listOf("SM8475", "qcom", "Snapdragon 8 Elite", "SM7675-AB")) {
            verify(soc, "-", dlc)
            for (missing in listOf("libOpenCL.so", "libQnnCpu.so", "libQnnGpu.so", "libQnnModelDlc.so")) {
                verify(soc, missing, ort)
            }
        }
        for (soc in listOf("MT6989", "ELITE", "SM88500", "Tensor", "EXYNOS2400")) verify(soc, "-", ort)
    }
}
