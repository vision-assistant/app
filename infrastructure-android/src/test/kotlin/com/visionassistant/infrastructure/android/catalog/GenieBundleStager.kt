package com.visionassistant.infrastructure.android.catalog

import com.visionassistant.domain.task.model.VlmGenerationConfig
import java.io.File
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonArray
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.put

internal object GenieBundleStager {
    private val json = Json { prettyPrint = true; ignoreUnknownKeys = true }

    private val legacySocSubdirAliases: Map<String, List<String>> = mapOf(
        "sm8850" to listOf("htp-v81-sm8850", "sm8850", "v81"),
        "sm8750" to listOf("htp-v79-sm8750", "sm8750", "v79", "s25"),
        "sm8650" to listOf("htp-v75-sm8650", "sm8650", "v75", "s24"),
        "sm8550" to listOf("htp-v73-sm8550", "sm8550", "v73", "s23"),
    )

    fun stageQwen3Vl4bBundle(bundleDir: File, socFamilyKey: String): Boolean {
        if (!bundleDir.exists() || !bundleDir.isDirectory) return false

        val hasGguf = bundleDir.walkTopDown().any { it.isFile && it.extension.equals("gguf", ignoreCase = true) }
        if (hasGguf) {
            listOf("gguf-q4km").forEach { sub ->
                val dir = File(bundleDir, sub)
                if (dir.isDirectory) {
                    dir.listFiles()?.forEach { f ->
                        if (f.isFile) {
                            val dst = File(bundleDir, f.name)
                            if (dst.exists()) dst.delete()
                            if (!f.renameTo(dst)) f.copyTo(dst, overwrite = true)
                        }
                    }
                    dir.deleteRecursively()
                }
            }
            return true
        }

        for (sharedName in listOf("stage2_qnn_shared", "shared")) {
            val sharedDir = File(bundleDir, sharedName)
            if (sharedDir.isDirectory) {
                sharedDir.listFiles()?.forEach { f ->
                    if (f.isFile) f.copyTo(File(bundleDir, f.name), overwrite = true)
                }
            }
        }

        val folderNames = legacySocSubdirAliases[socFamilyKey].orEmpty() + socFamilyKey
        val socDirCandidates = folderNames.distinct().flatMap { name ->
            listOf(
                File(bundleDir, "stage2_qnn_soc/$name"),
                File(bundleDir, name),
            )
        }
        val socDir = socDirCandidates.firstOrNull { dir ->
            dir.isDirectory && (dir.listFiles()?.any { it.extension.equals("bin", ignoreCase = true) } == true)
        }
        if (socDir != null) {
            socDir.listFiles()?.forEach { sub ->
                if (sub.isFile) {
                    val dest = File(bundleDir, sub.name)
                    if (dest.exists()) dest.delete()
                    if (!sub.renameTo(dest)) {
                        sub.copyTo(dest, overwrite = true)
                    }
                }
            }
            listOf(
                "htp-v81-sm8850", "htp-v79-sm8750", "htp-v75-sm8650", "htp-v73-sm8550",
                "sm8850", "sm8750", "sm8650", "sm8550",
                "v81", "v79", "v75", "v73",
                "s25", "s24", "s23",
                "stage2_qnn_soc", "stage2_qnn_shared", "shared",
            ).forEach { unused -> File(bundleDir, unused).deleteRecursively() }
        }

        bundleDir.listFiles()
            ?.filter { it.isFile && it.name.startsWith("genie_config") && it.extension.equals("json", ignoreCase = true) }
            ?.forEach { patchGenieConfigForQwen3Vl(it) }
        return true
    }

    fun patchGenieConfigForQwen3Vl(genieConfigFile: File) {
        if (!genieConfigFile.isFile) return
        val rootObj = runCatching {
            json.parseToJsonElement(genieConfigFile.readText(Charsets.UTF_8)).jsonObject
        }.getOrNull() ?: return

        val dialogOld = rootObj["dialog"]?.jsonObject ?: JsonObject(emptyMap())
        val ctxOld = dialogOld["context"]?.jsonObject ?: JsonObject(emptyMap())

        val patchedCtx = buildJsonObject {
            for ((k, v) in ctxOld) put(k, v)
            put("version", 1)
            if ("size" !in ctxOld) put("size", VlmGenerationConfig.DEFAULT_CONTEXT_WINDOW_TOKENS)
            put("bos-token", -1)
            if ("eos-token" !in ctxOld) put("eos-token", 151645)
            if ("pad-token" !in ctxOld) put("pad-token", 151643)
        }

        val engineOld = dialogOld["engine"]?.jsonObject ?: JsonObject(emptyMap())
        val modelOld = engineOld["model"]?.jsonObject ?: JsonObject(emptyMap())
        val patchedPosEnc = buildJsonObject {
            put("type", "rope")
            put("rope-dim", 64)
            put("rope-theta", 5000000.0)
            put(
                "rope-scaling",
                buildJsonObject {
                    put("rope-type", "qwen3vl-mrope")
                    put("time-step", 50)
                    put("spatial-merge-size", 2)
                    put(
                        "mrope-section",
                        buildJsonArray {
                            add(JsonPrimitive(24))
                            add(JsonPrimitive(20))
                            add(JsonPrimitive(20))
                        }
                    )
                }
            )
        }

        val patchedModel = buildJsonObject {
            for ((k, v) in modelOld) put(k, v)
            put("positional-encoding", patchedPosEnc)
        }
        val patchedEngine = buildJsonObject {
            for ((k, v) in engineOld) put(k, v)
            put("model", patchedModel)
        }
        val patchedDialog = buildJsonObject {
            for ((k, v) in dialogOld) put(k, v)
            put("context", patchedCtx)
            put("engine", patchedEngine)
        }
        val patchedRoot = buildJsonObject {
            for ((k, v) in rootObj) put(k, v)
            put("dialog", patchedDialog)
        }

        genieConfigFile.writeText(json.encodeToString(JsonObject.serializer(), patchedRoot) + "\n", Charsets.UTF_8)
    }
}
