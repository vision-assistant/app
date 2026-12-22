package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.infrastructure.android.catalog.GenieCompatibility
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledBundleReceipt
import com.visionassistant.infrastructure.android.delivery.receipt.InstalledFile
import com.visionassistant.infrastructure.android.delivery.transport.Sha256StreamVerifier
import java.io.File
import kotlin.io.path.createTempDirectory
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** Tests actual release metadata. Synthetic one-byte files check layout only, never inference. */
class ReleaseIndexTest {
    private val root = File("src/main/assets/releases")
    private val htp = PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN
    private val dlc = PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE
    private val ort = PortabilityTier.TIER_3_PORTABLE_ORT_LITERT
    private val source = HttpReleaseModelSource(HttpReleaseModelSource.DEFAULT_RELEASE_BASE_URL,
        initialCatalog = BundledCatalog { File(root, "catalog.json").readBytes() })

    private fun device(tier: PortabilityTier, soc: String = "sm8650", dsp: String = "v75") =
        DeviceProfile("maker", "phone", soc.uppercase(), soc, dsp.uppercase(), 8192, 4500, 8000, true, true,
            tier, tier != ort, genieRuntimeReady = tier == htp)

    private fun index(profile: DeviceProfile) =
        ReleaseIndex(source, { profile }) { File(root, "runtime-members.json").readBytes() }

    @Test
    fun setupProgressUsesOneScaleForCoreVisionAndResumedFilesOnEveryReleaseTarget() {
        val devices = listOf(device(ort), device(dlc), device(htp, "sm8550", "v73"),
            device(htp), device(htp, "sm8750", "v79"), device(htp, "sm8850", "v81"))
        for (profile in devices) {
            val release = index(profile)
            val all = BundleId.entries.associateWith { release.resolve(it) }
            val total = all.values.sumOf { it.transferBytes }
            val core = all - BundleId.VLM
            val vlm = mapOf(BundleId.VLM to all.getValue(BundleId.VLM))
            val first = release.progressFor(profile, all, false)
            val second = release.progressFor(profile, vlm, false)
            assertEquals(0, first.percent)
            var done = 0L
            for ((bundle, plan) in core) {
                done += plan.transferBytes
                assertEquals((done * 100 / total).toInt(), first.record(bundle, plan.transferBytes))
            }
            assertEquals(first.percent, second.percent)
            assertTrue(first.percent in 1..98)
            val bytes = vlm.getValue(BundleId.VLM).transferBytes
            val middle = second.record(BundleId.VLM, bytes / 2)
            assertEquals(((done + bytes / 2) * 100 / total).toInt(), middle)
            // Range ignored by a mirror on a retry should never visibly rewind the installation.
            assertEquals(middle, second.record(BundleId.VLM, 0L))
            assertEquals(99, second.record(BundleId.VLM, bytes))
            val resumed = release.progressFor(profile, all - BundleId.RUNTIME, false)
            assertEquals((all.getValue(BundleId.RUNTIME).transferBytes * 100 / total).toInt(), resumed.percent)
            val switch = release.progressFor(profile, vlm, true)
            assertEquals(0, switch.percent)
            assertEquals(50, switch.record(BundleId.VLM, (bytes + 1) / 2))
        }
    }

    @Test
    fun realCatalogAndRuntimeMembersMeetEveryLayout() = runTest {
        val devices = mapOf("sm8550" to "v73", "sm8650" to "v75", "sm8750" to "v79", "sm8850" to "v81")
            .map { (soc, dsp) -> device(htp, soc, dsp) } +
            listOf(device(dlc, "generic", "v69"), device(ort, "generic", "NONE"))
        val folder = createTempDirectory("plans").toFile()
        try {
            val report = File("build/reports/delivery/targets.tsv")
            report.parentFile?.mkdirs()
            val audit = ReleaseRouteAudit(requireNotNull(report.parentFile))
            report.writeText("soc\tdsp\trequested\tbundle\tinstalled\tfiles\ttransfer\tinstalledBytes\tpeakAdditional\tbackend\n")
            for (profile in devices) {
                val release = index(profile)
                for (id in BundleId.entries) {
                    val plan = release.resolve(id)
                    val recipe = plan.recipe
                    val dir = File(folder, "${profile.recommendedTier}/${profile.socFamilyKey}/${id.wireId}")
                    val initial = plan.additionalBytes(dir)
                    assertEquals(plan.installedBytes + plan.archiveScratch, initial)
                    assertEquals(recipe.tasks.size, recipe.tasks.map { it.remotePath }.toSet().size)
                    assertTrue(plan.members.values.all { it.bytes > 0 && it.sha256.matches(Regex("[0-9a-f]{64}")) })
                    plan.members.forEach { (name, _) ->
                        val fake = File(dir, name)
                        fake.parentFile?.mkdirs()
                        fake.writeBytes(byteArrayOf(1))
                    }
                    assertTrue("$id on $profile", BundleFiles.complete(id, dir, recipe.installedTier, recipe.dspArch))
                    audit.check(profile, id, plan, dir)
                    when (id) {
                        BundleId.RUNTIME -> {
                            assertEquals(383, plan.members.keys.count { it.startsWith("espeak-ng-data/") })
                            assertEquals(profile.recommendedTier == htp, plan.members.keys.any { it.startsWith("dsp/") })
                        }
                        BundleId.SPECIALISTS -> {
                            assertEquals(8, plan.members.keys.count { it.endsWith(".onnx") })
                            assertFalse(plan.members.keys.any { it.startsWith("piper-vie/") && it.endsWith(".dlc") })
                            val suffix = when (profile.recommendedTier) {
                                htp -> ".bin"
                                dlc -> ".dlc"
                                else -> ""
                            }
                            if (suffix.isNotEmpty()) assertEquals(7, plan.members.keys.count { it.endsWith(suffix) })
                        }
                        BundleId.VLM -> {
                            assertEquals(if (profile.recommendedTier == htp) htp else ort, recipe.installedTier)
                            assertFalse(recipe.tasks.any { it.remotePath.contains("vl-2b", ignoreCase = true) })
                            assertEquals(ort, release.resolve(id, release.portable()).recipe.installedTier)
                        }
                    }
                    report.appendText(listOf(profile.socFamilyKey, profile.htpArch, profile.recommendedTier,
                        id.wireId, recipe.installedTier, plan.members.size, plan.transferBytes, plan.installedBytes,
                        initial, recipe.backendLibrary).joinToString("\t") + "\n")
                }
            }
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun lowMemoryOrMissingProbeCannotEntitleHtpVlm() {
        val release = index(device(htp))
        val low = release.profile.copy(totalRamMb = 4096)
        val unknown = release.profile.copy(htpSmokeProbePassed = false)
        val mismatch = release.profile.copy(htpArch = "V73")
        val pluginMissing = release.profile.copy(genieRuntimeReady = false)
        for (profile in listOf(low, unknown, mismatch, pluginMissing)) {
            assertEquals(ort, release.resolve(BundleId.VLM, profile).recipe.installedTier)
        }
    }

    @Test
    fun pluginRequirementsGateOnlyTheVlmBeforeDownload() {
        val report = File("build/reports/delivery/genie-load.tsv").apply { requireNotNull(parentFile).mkdirs() }
        report.writeText("api\tbridge\tram_mib\tplugin\tprobes\tvlm_tier\tspecialist_tier\n")
        val release = index(device(htp))
        for (api in listOf(28, 29, 30, 35)) for (ready in listOf(false, true))
            for (ram in listOf(6143, 6144)) for (plugin in listOf(false, true)) {
                val probes = mutableListOf<String>()
                val present = GenieCompatibility.probe(api, ready, ram) {
                    probes += it
                    plugin
                }
                val expected = api >= 30 && ready && ram >= 6144
                assertEquals(if (expected) listOf("libgeniex_plugin_qairt.so") else emptyList<String>(), probes)
                val tier = if (ready) htp else ort
                val target = device(tier).copy(genieRuntimeReady = present, totalRamMb = ram)
                val vision = release.resolve(BundleId.VLM, target).recipe.installedTier
                val specialist = release.resolve(BundleId.RUNTIME, target).recipe.installedTier
                assertEquals(if (expected && plugin) htp else ort, vision)
                assertEquals(tier, specialist)
                report.appendText(listOf(api, ready, ram, plugin, probes.size, vision, specialist).joinToString("\t") + "\n")
            }
    }

    @Test
    fun leanRuntimeOtaPlanDownloadsOnlyEspeakDataAndDspSkelWithZeroCpuSharedLibraries() {
        val htpProfiles = mapOf("sm8550" to "V73", "sm8650" to "V75", "sm8750" to "V79", "sm8850" to "V81")
            .map { (soc, dsp) -> device(htp, soc, dsp) }
        for (profile in htpProfiles + listOf(device(dlc, "generic", "NONE"), device(ort, "generic", "NONE"))) {
            val plan = index(profile).resolve(BundleId.RUNTIME)
            val remotePaths = plan.recipe.tasks.map { it.remotePath }
            assertTrue(remotePaths.any { it == "runtime/espeak-ng-data/v1.0.0/espeak-ng-data.tar.gz" })
            assertTrue(plan.members.keys.none { it.startsWith("lib/") || it.endsWith("onnxruntime.so") })
            assertTrue("espeak-ng-data/vi_dict" in plan.members)
            if (profile.recommendedTier == htp) {
                val arch = profile.htpArch.lowercase()
                assertEquals(2, plan.recipe.tasks.size)
                assertTrue(remotePaths.any { it == "runtime/dsp/v1.0.0/$arch/qairt-${ReleasePin.QNN_SDK_ABI}-dsp-$arch.tar.gz" })
                assertTrue(plan.members.keys.any { it.startsWith("dsp/$arch/") && it.endsWith("Skel.so") })
            } else {
                assertEquals(1, plan.recipe.tasks.size)
                assertTrue(plan.members.keys.none { it.startsWith("dsp/") })
            }
        }
    }

    @Test
    fun unifiedSixModelPlansAndSmoothThreeTierFallbackAcrossDevices() {
        val download = HttpReleaseModelSource(
            HttpReleaseModelSource.DEFAULT_RELEASE_BASE_URL,
            initialCatalog = BundledCatalog { File(root, "catalog.json").readBytes() },
        )
        val profiles = mapOf("sm8550" to "V73", "sm8650" to "V75", "sm8750" to "V79", "sm8850" to "V81")
            .map { (soc, dsp) -> device(htp, soc, dsp) } +
            listOf(device(dlc, "generic", "NONE"), device(ort, "generic", "NONE"))
        for (profile in profiles) {
            val idx = ReleaseIndex(download, { profile }) { File(root, "runtime-members.json").readBytes() }
            for (id in BundleId.entries) {
                val plan = idx.resolve(id)
                val recipe = plan.recipe
                assertFalse(recipe.tasks.any { it.embedded })
                assertEquals(plan.installedBytes + plan.archiveScratch, plan.additionalBytes(File(root, "absent")))
                val destinations = recipe.tasks.filterNot { it.isTarGz }.map { it.relativeDestPath }
                assertEquals(destinations.size, destinations.toSet().size)
                assertEquals(recipe.tasks.size, recipe.tasks.map { it.remotePath }.toSet().size)
                assertTrue(plan.members.keys.containsAll(destinations))
                if (id == BundleId.SPECIALISTS) {
                    assertTrue(plan.members.keys.any { it.startsWith("yoloe-11s/") })
                    assertTrue(plan.members.keys.any { it.startsWith("vnd-banknote-fusion/") })
                    assertFalse(plan.members.keys.any { it.startsWith("yolo11n/") || it.startsWith("vnd-duy-fusion/") })
                    val vndPrefix = "vnd-banknote-fusion/"
                    assertTrue(plan.members.keys.any { it == "${vndPrefix}ort-onnx/detector.onnx" || it == "${vndPrefix}detector.onnx" })
                    assertTrue(plan.members.keys.any { it == "${vndPrefix}ort-onnx/classifier.onnx" || it == "${vndPrefix}classifier.onnx" })
                    when (profile.recommendedTier) {
                        PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN -> {
                            assertTrue("${vndPrefix}detector.bin" in plan.members)
                            assertTrue("${vndPrefix}classifier.bin" in plan.members)
                            assertTrue("yoloe-11s/detector.bin" in plan.members)
                        }
                        PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE -> {
                            assertTrue("${vndPrefix}detector.dlc" in plan.members)
                            assertTrue("${vndPrefix}classifier.dlc" in plan.members)
                            assertTrue("yoloe-11s/detector.dlc" in plan.members)
                        }
                        PortabilityTier.TIER_3_PORTABLE_ORT_LITERT -> {
                            assertTrue("${vndPrefix}detector.onnx" in plan.members)
                            assertTrue("${vndPrefix}classifier.onnx" in plan.members)
                            assertTrue("yoloe-11s/detector.onnx" in plan.members)
                        }
                    }
                }
            }
        }
    }

    @Test
    fun mismatchInAppCatalogIsNeverUsed() {
        val invalid = HttpReleaseModelSource(HttpReleaseModelSource.DEFAULT_RELEASE_BASE_URL,
            initialCatalog = BundledCatalog { File(root, "catalog.json").readBytes() + 32.toByte() })
        assertThrows(java.io.IOException::class.java) { invalid.fetchActiveCatalog() }
    }

    @Test
    fun alreadyStagedArchiveMembersCannotBeCountedAsResumableRangeDownloads() {
        val plan = index(device(ort)).resolve(BundleId.RUNTIME)
        val dir = createTempDirectory("runtime-staging").toFile()
        try {
            assertTrue(plan.reusableMembers.isEmpty())
            val member = plan.members.keys.first()
            File(dir, member).apply { requireNotNull(parentFile).mkdirs(); writeBytes(byteArrayOf(1)) }
            File(dir, "$member.part").writeBytes(byteArrayOf(2))
            assertEquals(plan.installedBytes + plan.archiveScratch, plan.additionalBytes(dir))
        } finally {
            dir.deleteRecursively()
        }
    }

    @Test
    fun partiallyTransferredGgufReservesOnlyRemainingSpace() {
        val plan = index(device(ort)).resolve(BundleId.VLM)
        val folder = createTempDirectory("partial").toFile()
        try {
            val path = plan.members.keys.first()
            val part = File(folder, "$path.part")
            part.writeText("123456789")
            assertEquals(plan.installedBytes - 9L, plan.additionalBytes(folder))
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun tamperExtraFilesAndInterruptedRenameFailClosed() = runTest {
        val folder = createTempDirectory("rollback").toFile()
        try {
            val id = BundleId.VLM
            val live = File(folder, id.wireId)
            val backup = File(folder, "${id.wireId}.previous")
            val stage = File(folder, "stage").apply { mkdirs() }
            val recipe = index(device(ort)).resolve(id)
            val meta = InstalledBundleReceipt(id.wireId, HttpReleaseModelSource.RELEASE_VERSION, 123L)
            val expected = recipe.members.mapValues { (name, _) ->
                val file = File(stage, name).apply { writeText("abc") }
                InstalledFile(3, Sha256StreamVerifier.computeHex(file))
            }
            val files = BundleFiles(folder) { key, receipt -> key == id && receipt.members == expected }
            assertTrue(files.seal(stage, id, meta))
            assertTrue(files.publish(id, stage))
            assertEquals(expected, files.validate(id)?.members)
            val extra = File(live, "untrusted")
            extra.writeText("x")
            assertNull(files.validate(id))
            extra.delete()
            assertTrue(live.renameTo(backup))
            assertNotNull(files.recover(id))
            assertTrue(live.isDirectory)
            assertFalse(backup.exists())
            assertTrue(live.copyRecursively(backup))
            val payload = File(live, expected.keys.first())
            payload.writeText("xyz")
            assertNull(files.validate(id))
            assertFalse(files.seal(live, id, meta))
            assertNotNull(files.recover(id))
            assertEquals("abc", payload.readText())
            assertFalse(backup.exists())
            payload.delete()
            assertNull(files.recover(id))
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun changingReceiptCannotPromoteUntrustedFiles() {
        val release = index(device(htp))
        val plan = release.resolve(BundleId.SPECIALISTS)
        val recipe = plan.recipe
        val meta = InstalledBundleReceipt(BundleId.SPECIALISTS.wireId, recipe.version, 123L, recipe.installedTier,
            artifactFormat = recipe.artifactFormat, backendLibrary = recipe.backendLibrary,
            runtimePlugin = recipe.runtimePlugin, dspArch = recipe.dspArch, members = plan.members)
        assertTrue(release.matches(BundleId.SPECIALISTS, meta))
        assertFalse(release.matches(BundleId.SPECIALISTS, meta.copy(installedTier = ort)))
        assertFalse(release.matches(BundleId.SPECIALISTS, meta.copy(members = plan.members - plan.members.keys.first())))
    }

    @Test
    fun bugApp16_r4VlmHtpBundleCompletenessChecksRequiredMetadataAndLadeBackwardCompat() {
        val folder = createTempDirectory("vlm_r4_complete").toFile()
        try {
            val coreFiles = listOf(
                "genie_config.json",
                "embedding_weights.raw",
                "vision_encoder.bin",
                "tokenizer.json",
                "htp_backend_ext_config.json",
                "part1_of_4.bin",
                "part2_of_4.bin",
                "part3_of_4.bin",
                "part4_of_4.bin",
            )
            // Legacy minimal bundle remains accepted for backward compatibility
            val legacy = File(folder, "legacy").apply { mkdirs() }
            coreFiles.forEach { File(legacy, it).writeText("x") }
            assertTrue(BundleFiles.complete(BundleId.VLM, legacy, htp, "v79"))

            // R4 HTP bundle with config.json, preprocessor_config.json, img-enc-htp.json, chat_template.json, merges.txt, genie_config_lade.json
            val r4 = File(folder, "r4").apply { mkdirs() }
            val r4Extra = listOf("config.json", "preprocessor_config.json", "img-enc-htp.json", "chat_template.json", "merges.txt", "genie_config_lade.json")
            (coreFiles + r4Extra).forEach { File(r4, it).writeText("x") }
            assertTrue(BundleFiles.complete(BundleId.VLM, r4, htp, "v79"))

            // Missing required R4 file (e.g. img-enc-htp.json or merges.txt when LADE/R4 markers exist) must fail completeness!
            val missingImgEnc = File(folder, "r4_missing_imgenc").apply { mkdirs() }
            (coreFiles + r4Extra - "img-enc-htp.json").forEach { File(missingImgEnc, it).writeText("x") }
            assertFalse(BundleFiles.complete(BundleId.VLM, missingImgEnc, htp, "v79"))

            val missingMerges = File(folder, "r4_missing_merges").apply { mkdirs() }
            (coreFiles + r4Extra - "merges.txt").forEach { File(missingMerges, it).writeText("x") }
            assertFalse(BundleFiles.complete(BundleId.VLM, missingMerges, htp, "v79"))
        } finally {
            folder.deleteRecursively()
        }
    }

    @Test
    fun runtimeDeliveryPlanResolvesDspPackageAcrossQairtVersionsWithoutHardcoded2500() {
        val sha = "a".repeat(64)
        val customCatalog = ReleaseCatalogDto(
            version = "1.0.1",
            repository = ReleasePin.REPOSITORY,
            toolchain = mapOf("qairt" to "2.51.40"),
            runtimePackages = mapOf(
                "espeak-ng-data" to ReleaseRuntimePackageDto(
                    path = "runtime/espeak-ng-data/v1.0.0/espeak-ng-data.tar.gz",
                    sizeBytes = 1024L,
                    sha256 = sha,
                ),
                "qairt-2.51.40-dsp-v79" to ReleaseRuntimePackageDto(
                    path = "runtime/dsp/v1.0.0/v79/qairt-2.51.40-dsp-v79.tar.gz",
                    sizeBytes = 2048L,
                    sha256 = "b".repeat(64),
                ),
            ),
            bundles = emptyMap(),
        )
        val plan = checkNotNull(
            ReleaseTierPlanner.resolveDeliveryPlan(customCatalog, BundleId.RUNTIME, device(htp, "sm8750", "v79")),
        )
        assertEquals(2, plan.tasks.size)
        assertTrue(plan.tasks.any { it.remotePath == "runtime/dsp/v1.0.0/v79/qairt-2.51.40-dsp-v79.tar.gz" })
    }
}
