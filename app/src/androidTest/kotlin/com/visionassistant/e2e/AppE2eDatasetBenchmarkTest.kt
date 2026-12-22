package com.visionassistant.e2e

import android.content.Context
import android.content.ContextWrapper
import android.os.Bundle
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import com.visionassistant.application.api.ResultText
import com.visionassistant.domain.task.FeatureMode
import com.visionassistant.domain.task.result.TaskOutput
import com.visionassistant.infrastructure.android.DataGraph
import com.visionassistant.infrastructure.android.inference.StageRecord
import java.io.File
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith

@RunWith(AndroidJUnit4::class)
class AppE2eDatasetBenchmarkTest {

    @Test
    fun smoke_dataGraphAndFormatterReady() = runBlocking {
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val dataGraph = DataGraph(targetContext)
        try {
            val promptCatalog = dataGraph.loadPromptCatalog()
            val cocoLexicon = dataGraph.loadCocoLexicon()
            val o365Lexicon = dataGraph.loadObjects365Lexicon()
            val trafficSigns = dataGraph.loadTrafficSigns()
            val modelCatalog = dataGraph.modelStore.loadCatalog()

            assertTrue(promptCatalog.scenePrompt.isNotBlank())
            assertTrue(promptCatalog.ocrPrompt.isNotBlank())
            assertFalse(cocoLexicon.isEmpty())
            assertFalse(o365Lexicon.isEmpty())
            assertFalse(trafficSigns.isEmpty())
            assertTrue(modelCatalog.bundles.isNotEmpty())
            assertTrue(ResultText.final(FeatureMode.SCENE, TaskOutput(streamText = "Sẵn sàng.", isFinal = true)).isNotBlank())
        } finally {
            dataGraph.close()
        }
    }

    @Test
    fun runManifestDatasetE2e() = runBlocking {
        val args = InstrumentationRegistry.getArguments()
        val targetContext = InstrumentationRegistry.getInstrumentation().targetContext
        val baseDir = targetContext.getExternalFilesDir(null) ?: targetContext.filesDir
        val scope = args.getString("scope") ?: "smoke"
        val manifestFile = File(
            args.getString("manifest") ?: File(baseDir, "bench_in/manifest.jsonl").absolutePath
        )
        val outDir = File(
            args.getString("out_dir") ?: File(baseDir, "bench_out").absolutePath
        ).apply { mkdirs() }

        val predictions = File(outDir, "predictions.jsonl")
        val metrics = File(outDir, "metrics_e2e.json")
        if (!manifestFile.isFile || manifestFile.length() == 0L) {
            metrics.writeText(JSONObject().put("status", "no_manifest_skipped").put("scope", scope)
                .put("manifest_path", manifestFile.absolutePath).put("samples", 0)
                .put("peak_pss_mb", readProcessPssMb()).toString(2))
            return@runBlocking
        }

        require(manifestFile.canonicalFile !in setOf(predictions.canonicalFile, metrics.canonicalFile))
        metrics.writeText(JSONObject().put("status", "incomplete").put("scope", scope).toString())
        val imported = stageExternalModelsIfPresent(targetContext, baseDir, args)
        val data = DataGraph(imported?.let { IsolatedModels(targetContext, it.home) } ?: targetContext)
        try {
            val catalog = data.modelStore.loadCatalog()
            val descriptors = installedDescriptors(data.modelStore)
            if (args.getString("cleanup_models_src").toBoolean()) imported?.removeVerifiedSource()
            val vision = DatasetVision(data, descriptors, catalog.systemSafetyPromptVi, data.loadPromptCatalog())
            val runner = DatasetRunner(data, vision, scope, manifestFile.parentFile)
            manifestFile.bufferedReader().useLines { lines ->
                predictions.bufferedWriter().use { writer ->
                    for (line in lines) {
                        if (line.isBlank()) continue
                        writer.write(runner.evaluate(JSONObject(line)).toString())
                        writer.newLine()
                    }
                }
            }
            val bindings = JSONObject()
            for ((role, descriptor) in descriptors) {
                bindings.put(role.wireId, JSONObject().put("tier", requireNotNull(descriptor.installedTier).name)
                    .put("revision", descriptor.bundleVersion))
            }
            metrics.writeText(runner.report().put("models", bindings).put("stage_header", StageRecord.HEADER)
                .put("model_source", if (imported == null) "installed" else "dataset").toString(2))
        } finally {
            try {
                data.specialistEngine.unloadAll()
                data.vlmEngine.unload()
            } finally {
                data.close()
            }
        }
    }

    private fun stageExternalModelsIfPresent(context: Context, baseDir: File, args: Bundle): DatasetImport? {
        val location = args.getString("models_src_dir")?.trim().orEmpty()
        val folder = if (location.isNotEmpty()) File(location) else File(baseDir, "bench_models")
        if (location.isEmpty() && !folder.listFiles().orEmpty().any { it.isDirectory }) return null
        return DatasetImport(folder, context.noBackupFilesDir).apply { stage(args.getString("reset_models").toBoolean()) }
    }

    private class IsolatedModels(context: Context, private val home: File) : ContextWrapper(context.applicationContext) {
        override fun getNoBackupFilesDir() = home
        override fun getApplicationContext(): Context = this
    }
}
