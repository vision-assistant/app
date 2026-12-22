package com.visionassistant.infrastructure.android.delivery.ota

import com.visionassistant.domain.task.BundleId
import com.visionassistant.domain.task.ModelRole
import com.visionassistant.domain.task.model.DeviceProfile
import com.visionassistant.domain.task.model.PortabilityTier
import com.visionassistant.infrastructure.android.audio.SpeechRoute
import com.visionassistant.infrastructure.android.inference.NativeSpecialistEngine
import com.visionassistant.infrastructure.android.inference.RouteSelector
import java.io.File
import org.junit.Assert.*

/** Exercise the APK planner and fallback selector with an empty device layout. No hardware metrics. */
internal class ReleaseRouteAudit(reports: File) {
    private val entries = File(reports,"members.tsv").apply {
        writeText("soc\tdsp\ttier\tbundle\torigin\tpath\tbytes\tsha256\tdestination\n")
    }
    private val routes = File(reports,"routes.tsv").apply {
        writeText("soc\tdsp\ttier\tmodel\tattempt\tstage\tbackend\textension\tproof\n")
    }
    private val ort = "libonnxruntime.so"
    private val cpu = "libQnnCpu.so"
    private val gpu = "libQnnGpu.so"
    private val htp = "libQnnHtp.so"

    suspend fun check(profile: DeviceProfile, id: BundleId, plan: ReleaseIndex.Plan, dir: File) {
        val prefix = listOf(profile.socFamilyKey,profile.htpArch,profile.recommendedTier)
        for (part in plan.recipe.tasks) {
            assertFalse(part.embedded)
            entries.appendText((prefix + listOf(id.wireId,"release",part.remotePath,
                part.expectedSizeBytes, part.expectedSha256Hex,part.relativeDestPath)).joinToString("\t")+"\n")
        }
        fun row(model: ModelRole, order: Int, step: String, library: String, extension: String, proof: String) {
            routes.appendText((prefix + listOf(model.wireId,order+1,step,library,extension,proof))
                .joinToString("\t")+"\n")
        }
        if (id == BundleId.VLM) {
            val recipe = plan.recipe
            val portable = recipe.artifactFormat == "gguf"
            val stages = if (portable) listOf("mmproj","decoder") else listOf("vision_encoder","decoder")
            for (stage in stages) {
                row(ModelRole.VISION_LANGUAGE,0,stage,recipe.runtimePlugin,recipe.artifactFormat,"install_plan")
            }
            return
        }
        if (id != BundleId.SPECIALISTS) return
        val expected = when (profile.recommendedTier) {
            PortabilityTier.TIER_1_QNN_HTP_CONTEXT_BIN -> listOf(htp,ort)
            PortabilityTier.TIER_2_QNN_DLC_ON_DEVICE -> listOf(gpu,cpu,ort)
            PortabilityTier.TIER_3_PORTABLE_ORT_LITERT -> listOf(ort)
        }
        for (key in listOf(ModelRole.OBJECT_DETECTOR, ModelRole.TRAFFIC_SIGN, ModelRole.BANKNOTE_FUSION)) {
            val paired = key == ModelRole.BANKNOTE_FUSION
            val paths = key.allWireIds.asSequence().map { subdir ->
                if (paired) NativeSpecialistEngine.resolvePairArtifactCandidates(
                    dir, subdir, "detector", "classifier", dir
                ) else NativeSpecialistEngine.resolveSingleArtifactCandidates(dir, subdir, "detector", dir)
            }.firstOrNull { it.isNotEmpty() }.orEmpty()
            assertEquals(expected,paths.map { File(it.backendPath).name })
            // Simulate failure at every prefix, including total loss of the accelerator.
            for (success in paths.indices) {
                val selector = RouteSelector()
                val calls = mutableListOf<String>()
                val last = selector.execute(key,ReleasePin.CATALOG_SHA,paths,{it.jniKey}) { candidate ->
                    calls += File(candidate.backendPath).name
                    candidate.takeIf { it == paths[success] }
                }
                assertEquals(expected.take(success+1),calls)
                assertEquals(paths[success],last)
                val cached = selector.execute(key,ReleasePin.CATALOG_SHA,paths,{it.jniKey}) { it }
                assertEquals(last,cached)
                if (paired) {
                    val second = requireNotNull(last.secondaryFile)
                    assertEquals(last.primaryFile.parent,second.parent)
                    assertEquals(last.primaryFile.extension,second.extension)
                    assertEquals("classifier",second.nameWithoutExtension)
                }
                assertEquals("detector",last.primaryFile.nameWithoutExtension)
                for (step in if (paired) listOf("detector","classifier") else listOf("detector")) {
                    row(key,success,step,calls.last(),last.primaryFile.extension,"selector_injected_failure")
                }
            }
        }
        val speech = SpeechRoute.resolve(profile.recommendedTier)
        assertEquals(expected,speech.map { it.main })
        for (index in speech.indices) {
            val key = ModelRole.SPEECH_TO_TEXT
            val route = RouteSelector().execute(key,ReleasePin.CATALOG_SHA,speech,{it.name}) {
                it.takeIf { selected -> selected == speech[index] }
            }
            for (step in listOf("frontend","encoder","decoder")) {
                val backend = if (step == "frontend") route.frontend else route.main
                val suffix = when (backend) { htp -> "bin"; ort -> "onnx"; else -> "dlc" }
                assertTrue(plan.members.keys.any { it.startsWith(key.wireId + "/") && it.endsWith("/$step.$suffix") })
                row(key,index,step,backend,suffix,"selector_injected_failure")
            }
        }
        assertEquals(1,plan.members.keys.count { it.endsWith("/piper_onnx_native.onnx") })
        assertFalse(plan.members.keys.any { it.startsWith("piper-vie/") && (it.endsWith(".dlc") || it.endsWith(".bin")) })
        row(ModelRole.TEXT_TO_SPEECH,0,"phonemes","libespeak-ng.so","data","install_plan")
        row(ModelRole.TEXT_TO_SPEECH,0,"piper_mono",ort,"onnx","install_plan")
    }
}
